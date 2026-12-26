package io.github.aidem12.hop.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import io.github.aidem12.hop.Hop
import io.github.aidem12.hop.R
import io.github.aidem12.hop.Shown
import io.github.aidem12.hop.core.Progress
import io.github.aidem12.hop.core.Saved
import io.github.aidem12.hop.core.State
import io.github.aidem12.hop.ui.MainActivity
import io.github.aidem12.hop.ui.errorText

/** Keeps Hop alive while it is always ready to receive or something is moving. The work itself is in Hop. */
class HopService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        try {
            startForeground(READY, current(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (e: IllegalStateException) {        // Android does not let it start now
            Log.w(Hop.TAG, "service: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        if (!Hop.active) stopSelf()
        return if (Hop.always) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() { running = false }

    companion object {
        private const val READY = 1
        private const val CHANNEL_READY = "ready"
        private const val CHANNEL_FILES = "files"
        @Volatile private var running = false

        /** Starts or stops it, by what Hop needs now. */
        fun update(context: Context) {
            val intent = Intent(context, HopService::class.java)
            if (!Hop.active) { if (running) context.stopService(intent); return }      // one that is starting sees it by itself
            if (running) return progress(context)
            try { context.startForegroundService(intent) } catch (e: IllegalStateException) { Log.i(Hop.TAG, "service: $e") }
        }

        private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

        private fun channels(context: Context) {
            val texts = context.inItsLanguage()
            manager(context).createNotificationChannels(listOf(
                NotificationChannel(CHANNEL_READY, texts.getString(R.string.channel_ready), NotificationManager.IMPORTANCE_MIN),
                NotificationChannel(CHANNEL_FILES, texts.getString(R.string.channel_files), NotificationManager.IMPORTANCE_DEFAULT)))
        }

        private fun builder(context: Context, channel: String) = Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_hop).setColor(context.getColor(R.color.hop_accent))
            .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))

        private fun current(context: Context): Notification {
            val texts = context.inItsLanguage()
            val sending = Hop.sending?.takeIf { !it.progress.state.over }
            val shown: Shown? = sending ?: Hop.receiving.firstOrNull()
            val notification = builder(context, CHANNEL_READY).setOngoing(true).setOnlyAlertOnce(true)
            if (shown == null) return notification.setContentTitle(texts.getString(R.string.ready)).build()
            val part = if (shown.progress.total > 0) (shown.progress.done * 100 / shown.progress.total).toInt() else 0
            return notification.setContentTitle(texts.getString(if (sending != null) R.string.sending else R.string.receiving, shown.peer))
                .setContentText(shown.progress.current).setProgress(100, part, shown.progress.state != State.Running).build()
        }

        private var last: Pair<String, Long>? = null

        fun progress(context: Context) {
            if (!running) return
            // Android drops the ones that come too often.
            val shown = Hop.sending?.takeIf { !it.progress.state.over } ?: Hop.receiving.firstOrNull()
            val now = "${shown?.progress?.id} ${shown?.progress?.state} ${shown?.progress?.finished}" to (shown?.progress?.let { if (it.total > 0) it.done * 20 / it.total else 0 } ?: 0)
            if (now == last) return
            last = now
            manager(context).notify(READY, current(context))
        }

        /** Something finished arriving, well or badly. */
        fun ended(context: Context, peer: String, progress: Progress, files: List<Saved>) {
            channels(context)
            update(context)
            if (progress.state == State.Cancelled || !Hop.notices) return
            val texts = context.inItsLanguage()
            val done = progress.state == State.Done
            val text = if (!done) errorText(texts, progress.error) else if (files.size == 1) files[0].name else texts.resources.getQuantityString(R.plurals.files, files.size, files.size)
            val title = if (done) "${texts.getString(R.string.received)} · $peer" else texts.getString(R.string.not_received, peer)
            val notification = builder(context, CHANNEL_FILES).setContentTitle(title).setContentText(text).setAutoCancel(true)
            manager(context).notify(progress.id.hashCode() or 2, notification.build())
        }
    }
}

/** Ready again after the phone restarts. HopApp has already started everything by now. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Hop.always && Hop.peers.all.isNotEmpty()) HopService.update(context)
    }
}
