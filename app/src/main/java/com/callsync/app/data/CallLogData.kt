package com.callsync.app.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.util.Log
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File

/** What happened on a call, from the phone's call log. */
enum class CallKind { INCOMING, OUTGOING, MISSED, REJECTED, OTHER }

/** One row of the phone's own call history. */
data class CallEntry(
    /** CallLog._ID: stable for the life of the row, used as the sync key. */
    val id: Long,
    val number: String,
    val cachedName: String?,
    val kind: CallKind,
    val dateMs: Long,
    val durationSeconds: Long,
) {
    fun displayName(): String = cachedName?.takeIf { it.isNotBlank() } ?: number.ifBlank { "Unknown number" }
    val contactKey: String get() = contactKey(number)
}

/**
 * Normalises a phone number so "+49 171 1234567" and "0171 1234567" are the
 * same contact: digits only, compared on the last 9. Blank/withheld numbers all
 * share the key "hidden".
 */
fun contactKey(number: String): String {
    val digits = number.filter { it.isDigit() }
    return if (digits.isEmpty()) "hidden" else digits.takeLast(9)
}

object CallLogReader {
    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    /** Calls since [sinceMs], newest first. Empty without READ_CALL_LOG. */
    fun since(context: Context, sinceMs: Long, limit: Int = 500): List<CallEntry> {
        if (!hasPermission(context)) return emptyList()
        val projection = arrayOf(
            CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION,
        )
        val out = mutableListOf<CallEntry>()
        runCatching {
            // No "LIMIT" in the sort string: some Android builds reject it.
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI, projection,
                "${CallLog.Calls.DATE} >= ?", arrayOf(sinceMs.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val kind = when (c.getInt(3)) {
                        CallLog.Calls.INCOMING_TYPE -> CallKind.INCOMING
                        CallLog.Calls.OUTGOING_TYPE -> CallKind.OUTGOING
                        CallLog.Calls.MISSED_TYPE -> CallKind.MISSED
                        CallLog.Calls.REJECTED_TYPE -> CallKind.REJECTED
                        CallLog.Calls.BLOCKED_TYPE -> null // calls you blocked never reach Notion
                        else -> CallKind.OTHER
                    } ?: continue
                    out += CallEntry(
                        id = c.getLong(0),
                        number = c.getString(1).orEmpty(),
                        cachedName = c.getString(2)?.takeIf { it.isNotBlank() },
                        kind = kind,
                        dateMs = c.getLong(4),
                        durationSeconds = c.getLong(5),
                    )
                }
            }
        }.onFailure { Log.w("CallLogReader", "call log query failed", it) }
        return out
    }
}

/** A finished transcript of a recorded call, waiting to be attached to its call-log row. */
@Serializable
data class StoredTranscript(
    val startedAtMs: Long,
    val durationSeconds: Long,
    val text: String,
)

/**
 * Transcripts of recorded calls, kept in filesDir/transcripts/. Matched to a
 * call-log row by time: the recording starts after the call does and ends
 * before the row's end (plus slack), which is unambiguous because calls on one
 * phone don't overlap. Number isn't used: at hang-up the call log can still
 * show the previous call's number.
 */
object TranscriptStore {
    private val JSON = Json { ignoreUnknownKeys = true }
    private fun dir(context: Context) = File(context.filesDir, "transcripts").apply { mkdirs() }

    fun save(context: Context, t: StoredTranscript) {
        File(dir(context), "${t.startedAtMs}.json")
            .writeText(JSON.encodeToString(StoredTranscript.serializer(), t))
    }

    fun all(context: Context): List<StoredTranscript> =
        dir(context).listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            runCatching { JSON.decodeFromString(StoredTranscript.serializer(), f.readText()) }.getOrNull()
        }

    fun findFor(call: CallEntry, transcripts: List<StoredTranscript>): StoredTranscript? =
        transcripts.firstOrNull { recordedDuring(call, it.startedAtMs) }

    /** True if a recording that began at [startedAtMs] belongs to [call]. */
    fun recordedDuring(call: CallEntry, startedAtMs: Long): Boolean {
        val callEnd = call.dateMs + call.durationSeconds * 1000 + MATCH_SLACK_MS
        return startedAtMs in (call.dateMs - MATCH_SLACK_MS)..callEnd
    }

    private const val MATCH_SLACK_MS = 30_000L
}

/** A call that has a page in Notion. */
@Serializable
data class SyncedCall(
    val pageId: String,
    val url: String? = null,
    val contactKey: String,
    val hasTranscript: Boolean = false,
)

/** Call-log id -> its Notion page. The source of truth for "is this call in Notion". */
object SyncedCallsStore {
    private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val SER = MapSerializer(Long.serializer(), SyncedCall.serializer())
    private fun file(context: Context) = File(context.filesDir, "synced_calls.json")

    @Synchronized
    fun all(context: Context): Map<Long, SyncedCall> = runCatching {
        val f = file(context)
        if (f.exists()) JSON.decodeFromString(SER, f.readText()) else emptyMap()
    }.getOrDefault(emptyMap())

    @Synchronized
    fun put(context: Context, callId: Long, call: SyncedCall) = write(context, all(context) + (callId to call))

    @Synchronized
    fun remove(context: Context, callId: Long) = write(context, all(context) - callId)

    private fun write(context: Context, map: Map<Long, SyncedCall>) {
        val f = file(context)
        val tmp = File(f.parentFile, "${f.name}.tmp")
        tmp.writeText(JSON.encodeToString(SER, map))
        tmp.renameTo(f)
    }
}

/** Contacts the user switched off: their calls never go to Notion. */
object ExcludedContacts {
    private const val PREFS = "callsync_excluded"
    private const val K_KEYS = "keys"
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun all(context: Context): Set<String> = prefs(context).getStringSet(K_KEYS, emptySet()).orEmpty()

    fun isExcluded(context: Context, number: String) = contactKey(number) in all(context)

    fun set(context: Context, number: String, excluded: Boolean) {
        val key = contactKey(number)
        val next = all(context).toMutableSet().apply { if (excluded) add(key) else remove(key) }
        prefs(context).edit().putStringSet(K_KEYS, next).apply()
    }
}

