package com.callsync.app.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.callsync.app.MainActivity
import com.callsync.app.data.AppSettings
import com.callsync.app.shizuku.ShizukuManager

/**
 * Checks everything CallSync needs and keeps one "CallSync can't record calls"
 * notification up while something is wrong, so a silent failure (Shizuku not
 * started after a reboot, a permission turned off) is noticed before the call
 * that should have been recorded, not after.
 *
 * Run by the call watcher every 2 minutes and by the 15-minute sync worker, so
 * it also fires when the watcher itself has died.
 */
object HealthMonitor {

    /** @param critical true if calls can't be recorded at all because of it. */
    data class Problem(val text: String, val critical: Boolean)

    fun problems(context: Context, watcherExpected: Boolean = false): List<Problem> {
        val out = mutableListOf<Problem>()
        fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

        if (watcherExpected && !RecorderState.serviceRunning.value) {
            out += Problem("The call watcher stopped. Open CallSync to restart it.", true)
        }
        if (!granted(Manifest.permission.READ_PHONE_STATE)) {
            out += Problem("Phone permission is off, so CallSync can't see calls start.", true)
        }
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            out += Problem("Microphone permission is off.", true)
        }
        when {
            !ShizukuManager.isShizukuReady() ->
                out += Problem("Shizuku isn't running. Open Shizuku and start it (Wireless debugging).", true)
            !ShizukuManager.hasPermission() ->
                out += Problem("CallSync isn't allowed in Shizuku. Grant it in CallSync settings.", true)
            !ShizukuManager.isRecorderReady() ->
                out += Problem("The recorder isn't connected to Shizuku. Open CallSync to reconnect.", true)
        }
        if (!granted(Manifest.permission.READ_CALL_LOG)) {
            out += Problem("Call history access is off, so calls aren't sent to Notion.", false)
        }
        if (AppSettings.askBeforeRecording(context) && !Settings.canDrawOverlays(context)) {
            out += Problem("The Record bubble can't show over the call screen.", false)
        }
        if (AppSettings.notionToken(context).isBlank() || AppSettings.notionDatabaseId(context).isBlank()) {
            out += Problem("Notion isn't connected.", false)
        }
        if (AppSettings.deepgramKey(context).isBlank()) {
            out += Problem("No Deepgram key, so recordings can't be transcribed.", false)
        }
        return out
    }

    /**
     * Show, update or clear the problem notification. It buzzes only when the
     * set of problems changes, or once an hour if it was swiped away while the
     * problem is still there.
     */
    fun report(context: Context, problems: List<Problem>) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (problems.isEmpty()) {
            mgr.cancel(NOTIF_ID)
            prefs.edit().remove(K_SIGNATURE).apply()
            return
        }
        val signature = problems.joinToString("|") { it.text }
        val showing = mgr.activeNotifications.any { it.id == NOTIF_ID }
        val changed = signature != prefs.getString(K_SIGNATURE, null)
        val lastPost = prefs.getLong(K_LAST_POST, 0L)
        val dueAgain = !showing && System.currentTimeMillis() - lastPost > REMIND_MS
        if (!changed && (showing || !dueAgain)) return

        mgr.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Problems", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Tells you when CallSync can't record or sync calls"
            }
        )
        val open = PendingIntent.getActivity(
            context, 20,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = if (problems.any { it.critical }) "CallSync can't record calls"
        else "CallSync needs attention"
        val body = problems.joinToString("\n") { "• ${it.text}" }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(problems.first().text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setColor(0xFFC62828.toInt())
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        runCatching { mgr.notify(NOTIF_ID, notification) }
        prefs.edit().putString(K_SIGNATURE, signature)
            .putLong(K_LAST_POST, System.currentTimeMillis()).apply()
    }

    private const val CHANNEL_ID = "callsync_problems"
    private const val NOTIF_ID = 44
    private const val PREFS = "callsync_health"
    private const val K_SIGNATURE = "signature"
    private const val K_LAST_POST = "last_post"
    private const val REMIND_MS = 60 * 60 * 1000L
}
