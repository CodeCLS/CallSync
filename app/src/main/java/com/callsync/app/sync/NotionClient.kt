package com.callsync.app.sync

import com.callsync.app.data.AppSettings
import com.callsync.app.data.CallEntry
import com.callsync.app.data.CallKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A created Notion page. */
data class NotionPage(val id: String, val url: String?)

/**
 * One Notion page per call in the phone's call log. The database only needs
 * `Name` (title) and `Date`: the title carries who + how long, the Date runs
 * from call start to call end, and the body holds the details and, for recorded
 * calls, the transcript.
 */
class NotionClient(
    private val token: String = AppSettings.notionToken(),
    private val databaseId: String = AppSettings.notionDatabaseId(),
    private val recordedBy: String = AppSettings.userName(),
    private val client: OkHttpClient = OkHttpClient(),
) {
    val isConfigured: Boolean get() = token.isNotBlank() && databaseId.isNotBlank()

    /** @return the page, or null on failure (caller retries). */
    fun createCallPage(call: CallEntry, transcript: String?): NotionPage? {
        val payload = buildJsonObject {
            putJsonObject("parent") { put("database_id", databaseId) }
            putJsonObject("properties") {
                putJsonObject("Name") {
                    putJsonArray("title") {
                        addJsonObject { putJsonObject("text") { put("content", title(call)) } }
                    }
                }
                putJsonObject("Date") {
                    putJsonObject("date") {
                        put("start", iso8601(call.dateMs))
                        if (call.durationSeconds > 0) {
                            put("end", iso8601(call.dateMs + call.durationSeconds * 1000))
                        }
                    }
                }
            }
            putJsonArray("children") {
                paragraph(detailsLine(call, recorded = transcript != null))
                if (transcript != null) transcriptBlocks(transcript)
            }
        }
        val json = send(post("https://api.notion.com/v1/pages", payload)) ?: return null
        val id = json["id"]?.jsonPrimitive?.content ?: return null
        return NotionPage(id, json["url"]?.jsonPrimitive?.content)
    }

    /** Add a transcript to a page created before the transcript was ready. */
    fun appendTranscript(pageId: String, transcript: String): Boolean {
        val blocks = buildJsonArray { transcriptBlocks(transcript) }
        // Notion accepts at most 100 blocks per append.
        return blocks.chunked(100).all { chunk ->
            val body = buildJsonObject { put("children", kotlinx.serialization.json.JsonArray(chunk)) }
            val req = Request.Builder()
                .url("https://api.notion.com/v1/blocks/$pageId/children")
                .headers()
                .patch(body.toString().toRequestBody(JSON_TYPE))
                .build()
            send(req) != null
        }
    }

    /** Move a page to Notion's trash (restorable there for 30 days). 404 counts as done. */
    fun archivePage(pageId: String): Boolean {
        val body = buildJsonObject { put("archived", true) }
        val req = Request.Builder()
            .url("https://api.notion.com/v1/pages/$pageId")
            .headers()
            .patch(body.toString().toRequestBody(JSON_TYPE))
            .build()
        return runCatching {
            client.newCall(req).execute().use { it.isSuccessful || it.code == 404 }
        }.getOrDefault(false)
    }

    /**
     * Check the token can see the database. Returns null on success, or a short
     * human-readable error for the onboarding screen.
     */
    fun verify(): String? {
        if (token.isBlank()) return "Notion token is empty"
        if (databaseId.isBlank()) return "Database ID is empty"
        val request = Request.Builder()
            .url("https://api.notion.com/v1/databases/$databaseId")
            .headers()
            .get()
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                when (resp.code) {
                    200 -> null
                    401 -> "Token rejected — check you copied the whole secret"
                    404 -> "Database not found — open it in Notion, ••• → Connections → add your integration"
                    else -> "Notion returned HTTP ${resp.code}"
                }
            }
        }.getOrElse { "Network error: ${it.message}" }
    }

    // ---- content ------------------------------------------------------------

    private fun title(call: CallEntry): String {
        val who = call.displayName()
        return when (call.kind) {
            CallKind.MISSED -> "Missed call · $who"
            CallKind.REJECTED -> "Declined call · $who"
            else -> if (call.durationSeconds == 0L) "Call · $who · no answer"
            else "Call · $who · ${formatDuration(call.durationSeconds)}"
        }
    }

    private fun detailsLine(call: CallEntry, recorded: Boolean): String {
        val who = if (call.cachedName == null || call.number.isBlank()) call.displayName()
        else "${call.cachedName} (${call.number})"
        val local = SimpleDateFormat("EEE d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(call.dateMs))
        val by = if (recordedBy.isBlank()) "" else " · $recordedBy's phone"
        val rec = if (recorded) " · recorded" else ""
        return "📞 $who · ${call.kind.name.lowercase()} · ${formatDuration(call.durationSeconds)} · $local$rec$by"
    }

    private fun JsonArrayBuilder.transcriptBlocks(transcript: String) {
        addJsonObject {
            put("object", "block")
            put("type", "heading_3")
            putJsonObject("heading_3") { richText("Transcript") }
        }
        val text = transcript.ifBlank { "(recorded, but nobody spoke)" }
        // Notion caps one rich_text string at 2000 chars.
        text.chunked(1900).forEach { paragraph(it) }
    }

    private fun JsonArrayBuilder.paragraph(text: String) {
        addJsonObject {
            put("object", "block")
            put("type", "paragraph")
            putJsonObject("paragraph") { richText(text) }
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.richText(text: String) {
        putJsonArray("rich_text") {
            addJsonObject {
                put("type", "text")
                putJsonObject("text") { put("content", text) }
            }
        }
    }

    // ---- http ---------------------------------------------------------------

    private fun Request.Builder.headers(): Request.Builder = this
        .header("Authorization", "Bearer $token")
        .header("Notion-Version", "2022-06-28")
        .header("Content-Type", "application/json")

    private fun post(url: String, body: JsonObject): Request =
        Request.Builder().url(url).headers().post(body.toString().toRequestBody(JSON_TYPE)).build()

    /** @return the parsed response body on 2xx, else null. */
    private fun send(req: Request): JsonObject? = runCatching {
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                android.util.Log.w("NotionClient", "${req.method} ${req.url.encodedPath} -> HTTP ${resp.code}: ${resp.body?.string()?.take(300)}")
                return null
            }
            Json.parseToJsonElement(resp.body?.string().orEmpty().ifBlank { "{}" }).jsonObject
        }
    }.getOrNull()

    private fun iso8601(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs))
    }

    companion object {
        private val JSON_TYPE = "application/json".toMediaType()

        fun formatDuration(seconds: Long): String {
            val m = seconds / 60
            val s = seconds % 60
            return if (m > 0) "${m}m ${s}s" else "${s}s"
        }
    }
}
