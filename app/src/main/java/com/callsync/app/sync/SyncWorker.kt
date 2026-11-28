package com.callsync.app.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.callsync.app.data.RecordingMeta
import com.callsync.app.data.StoredTranscript
import com.callsync.app.data.TranscriptStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Recording pipeline: transcribe → save the transcript for [CallLogSyncWorker].
 *
 * Durability model:
 *  - Each recording gets a sidecar JSON ("<audio>.m4a.json") holding its full
 *    [RecordingMeta]. It is written *before* the work is enqueued.
 *  - WorkManager persists the job and retries with exponential backoff on
 *    transient failure (no network, API down) — this survives app death and
 *    reboot.
 *  - Only on confirmed success is the audio moved into recordings/synced/ and
 *    the sidecar deleted. Anything still carrying a sidecar is "pending".
 *  - [enqueuePending] rescans on app/service start and re-queues every pending
 *    recording, so nothing is lost even if a job was dropped or never scheduled.
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    // TODO: swap this line to change providers.
    private val transcriber: TranscriptionProvider = HttpTranscriptionProvider()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val audioPath = inputData.getString(KEY_PATH) ?: return@withContext Result.failure()
        val audio = File(audioPath)
        val sidecar = sidecarFor(audio)

        if (!audio.exists()) {
            Log.e(TAG, "audio missing, dropping: $audioPath")
            sidecar.delete()
            return@withContext Result.failure()
        }
        val meta = readMeta(sidecar) ?: run {
            Log.e(TAG, "sidecar unreadable: ${sidecar.path}")
            return@withContext Result.failure()
        }

        val transcript = runCatching { transcriber.transcribe(audio) }.getOrNull()
        if (transcript == null) {
            // null = the transcription call itself failed (no network, API error).
            // Transient: keep the file and retry later.
            Log.w(TAG, "transcription failed; will retry: ${audio.name}")
            return@withContext Result.retry()
        }

        // Hand the transcript to the call-log sync, which attaches it to this
        // call's Notion page (creating the page, or appending if it exists).
        TranscriptStore.save(
            applicationContext,
            StoredTranscript(meta.startedAtEpochMs, meta.durationSeconds, transcript),
        )
        markSynced(audio, sidecar)
        CallLogSyncWorker.enqueueSoon(applicationContext, delaySeconds = 0)
        com.callsync.app.service.RecorderState.lastEvent.value = "Transcribed call (${meta.displayName()})"
        Log.i(TAG, "transcribed ${audio.name}")
        Result.success()
    }

    private fun readMeta(sidecar: File): RecordingMeta? =
        runCatching { JSON.decodeFromString(RecordingMeta.serializer(), sidecar.readText()) }.getOrNull()

    private fun markSynced(audio: File, sidecar: File) {
        runCatching {
            val syncedDir = File(audio.parentFile, "synced").apply { mkdirs() }
            audio.renameTo(File(syncedDir, audio.name))
            sidecar.delete()
        }
    }

    companion object {
        private const val TAG = "SyncWorker"
        private const val KEY_PATH = "path"

        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun sidecarFor(audio: File): File = File(audio.parentFile, "${audio.name}.json")

        /** Persist the sidecar, then schedule a sync for this recording. */
        fun enqueue(context: Context, meta: RecordingMeta) {
            val audio = File(meta.filePath)
            runCatching {
                sidecarFor(audio).writeText(JSON.encodeToString(RecordingMeta.serializer(), meta))
            }.onFailure { Log.e(TAG, "could not write sidecar for ${audio.name}", it) }
            schedule(context, audio)
        }

        /** Rescan the recordings folder and re-queue anything still pending. */
        fun enqueuePending(context: Context) {
            val dir = File(context.getExternalFilesDir(null), "recordings")
            val sidecars = dir.listFiles { f -> f.isFile && f.name.endsWith(".m4a.json") } ?: return
            var count = 0
            for (sc in sidecars) {
                val audio = File(dir, sc.name.removeSuffix(".json"))
                if (audio.exists()) { schedule(context, audio); count++ } else sc.delete()
            }
            if (count > 0) Log.i(TAG, "re-queued $count pending recording(s)")
        }

        private fun schedule(context: Context, audio: File) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(Data.Builder().putString(KEY_PATH, audio.absolutePath).build())
                .build()
            // KEEP: if a job for this file is already queued/running, don't stack another.
            WorkManager.getInstance(context).enqueueUniqueWork(
                "sync_${audio.name}", ExistingWorkPolicy.KEEP, request,
            )
        }
    }
}
