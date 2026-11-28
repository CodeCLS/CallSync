package com.callsync.app.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.callsync.app.data.AppSettings
import com.callsync.app.data.CallLogReader
import com.callsync.app.data.ExcludedContacts
import com.callsync.app.data.RecordingMeta
import com.callsync.app.data.SyncedCall
import com.callsync.app.data.SyncedCallsStore
import com.callsync.app.data.TranscriptStore
import com.callsync.app.service.RecorderState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Mirrors the phone's call log into Notion, with no action from the user.
 *
 * Each run reconciles three things:
 *  1. Every call since [AppSettings.syncSinceMs] whose contact isn't excluded
 *     gets one Notion page (title, start/end time, duration).
 *  2. A recorded call's transcript goes on that page: in the page at creation
 *     if it's ready, or appended later when transcription finishes.
 *  3. Pages of contacts the user has since excluded are moved to Notion's trash,
 *     so "don't send" also takes back what was already sent.
 *
 * Runs after every call, after every transcript, when the user toggles a
 * contact, and every 15 minutes as a safety net. A failed Notion call leaves
 * that call for the next run, so nothing is lost.
 */
class CallLogSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        reviveWatcher()
        // Periodic and one-off runs are separate unique works and could overlap;
        // the lock keeps them from creating the same page twice.
        lock.withLock { syncOnce() }
    }

    private suspend fun syncOnce(): Result {
        val ctx = applicationContext
        val notion = NotionClient()
        if (!notion.isConfigured || !CallLogReader.hasPermission(ctx)) return Result.success()

        migrateOldHistory(ctx)
        val excluded = ExcludedContacts.all(ctx)
        var failures = 0

        // 3. Take back pages of contacts that are now excluded.
        for ((callId, synced) in SyncedCallsStore.all(ctx)) {
            if (synced.contactKey !in excluded) continue
            if (notion.archivePage(synced.pageId)) SyncedCallsStore.remove(ctx, callId) else failures++
            delay(RATE_DELAY_MS)
        }

        // 1 + 2. Create missing pages, attach late transcripts. Oldest first so
        // the Notion database fills in chronological order.
        val calls = CallLogReader.since(ctx, AppSettings.syncSinceMs(ctx)).reversed()
        val transcripts = TranscriptStore.all(ctx)
        val pendingRecordings = pendingRecordingStarts(ctx)
        var created = 0
        for (call in calls) {
            if (call.contactKey in excluded) continue
            val synced = SyncedCallsStore.all(ctx)[call.id]
            val transcript = TranscriptStore.findFor(call, transcripts)

            if (synced == null) {
                // A recording of this call is still being transcribed: wait for it
                // (it re-triggers this sync) so the page gets the transcript at once.
                if (transcript == null && pendingRecordings.any { TranscriptStore.recordedDuring(call, it) }) continue
                val page = notion.createCallPage(call, transcript?.text)
                if (page == null) { failures++; continue }
                SyncedCallsStore.put(
                    ctx, call.id,
                    SyncedCall(page.id, page.url, call.contactKey, hasTranscript = transcript != null),
                )
                created++
                delay(RATE_DELAY_MS)
            } else if (!synced.hasTranscript && transcript != null) {
                if (notion.appendTranscript(synced.pageId, transcript.text)) {
                    SyncedCallsStore.put(ctx, call.id, synced.copy(hasTranscript = true))
                } else failures++
                delay(RATE_DELAY_MS)
            }
        }

        if (created > 0) RecorderState.lastEvent.value = "Sent $created call(s) to Notion"
        Log.i(TAG, "sync done: created=$created failures=$failures")
        return if (failures > 0) Result.retry() else Result.success()
    }

    /**
     * Safety net for the call watcher: if it died (killed by the system, app
     * updated), start it again; it then runs its own health check. If Android
     * refuses the start, raise the problem notification from here, since nothing
     * else is left to do it.
     */
    private fun reviveWatcher() {
        val ctx = applicationContext
        if (!AppSettings.isOnboarded(ctx) || !AppSettings.watcherWanted(ctx)) return
        if (RecorderState.serviceRunning.value) return
        runCatching { com.callsync.app.service.CallRecordingService.start(ctx) }.onFailure {
            Log.w(TAG, "could not restart the call watcher", it)
            com.callsync.app.service.HealthMonitor.report(
                ctx,
                listOf(com.callsync.app.service.HealthMonitor.Problem(
                    "The call watcher stopped and couldn't restart. Open CallSync to start it.", true,
                )),
            )
        }
    }

    /**
     * Version 0.1 created pages for recorded calls itself and kept them in
     * call_history.json. Link those pages to their call-log rows once, so the
     * backfill doesn't send the same calls to Notion a second time.
     */
    private fun migrateOldHistory(ctx: Context) {
        val old = File(ctx.filesDir, "call_history.json")
        if (!old.exists()) return
        runCatching {
            val calls = CallLogReader.since(ctx, AppSettings.syncSinceMs(ctx))
            META_JSON.parseToJsonElement(old.readText()).jsonArray.forEach { el ->
                val rec = el.jsonObject
                val url = rec["notionUrl"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                val startedAt = rec["startedAtEpochMs"]?.jsonPrimitive?.longOrNull ?: return@forEach
                // Page id = the last 32 hex chars of the page URL.
                val pageId = url.substringAfterLast('-').substringAfterLast('/').takeLast(32)
                val call = calls.firstOrNull { TranscriptStore.recordedDuring(it, startedAt) } ?: return@forEach
                SyncedCallsStore.put(ctx, call.id, SyncedCall(pageId, url, call.contactKey, hasTranscript = true))
            }
        }.onFailure { Log.w(TAG, "old history migration failed", it) }
        old.renameTo(File(ctx.filesDir, "call_history.migrated.json"))
    }

    /** Start times of recordings that still wait for transcription (sidecar present). */
    private fun pendingRecordingStarts(ctx: Context): List<Long> {
        val dir = File(ctx.getExternalFilesDir(null), "recordings")
        val maxAge = System.currentTimeMillis() - PENDING_WAIT_MS
        return dir.listFiles { f -> f.name.endsWith(".m4a.json") }.orEmpty().mapNotNull { f ->
            runCatching { META_JSON.decodeFromString(RecordingMeta.serializer(), f.readText()) }
                .getOrNull()?.startedAtEpochMs
                // Don't hold a call back forever if transcription keeps failing.
                ?.takeIf { it > maxAge }
        }
    }

    companion object {
        private const val TAG = "CallLogSyncWorker"
        private const val ONE_OFF = "calllog_sync"
        private const val PERIODIC = "calllog_sync_periodic"
        /** Notion allows ~3 requests/second per integration. */
        private const val RATE_DELAY_MS = 350L
        /** How long a call waits for its recording's transcript before syncing without it. */
        private const val PENDING_WAIT_MS = 60 * 60 * 1000L

        private val lock = Mutex()
        private val META_JSON = Json { ignoreUnknownKeys = true }

        private val network = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /**
         * Sync shortly. The default delay gives the phone time to write the
         * call-log row after hang-up.
         */
        fun enqueueSoon(context: Context, delaySeconds: Long = 5) {
            val request = OneTimeWorkRequestBuilder<CallLogSyncWorker>()
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setConstraints(network)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            // APPEND_OR_REPLACE: a run requested mid-sync still happens afterwards.
            WorkManager.getInstance(context)
                .enqueueUniqueWork(ONE_OFF, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        /** Safety net: catches calls made while the watcher wasn't running. */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<CallLogSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(network)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
