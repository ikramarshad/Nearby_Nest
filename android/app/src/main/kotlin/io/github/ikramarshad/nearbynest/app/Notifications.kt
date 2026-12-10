package io.github.ikramarshad.nearbynest.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

object Notifications {
    const val CH_PROGRESS = "progress"
    const val CH_REQUESTS = "requests"
    const val CH_DONE = "done"
    const val ID_SERVICE = 1
    private const val ID_PAIRING = 2
    private const val ID_INFO = 3

    fun createChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Transfers in progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_REQUESTS, "Incoming requests and PINs", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Finished transfers", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun allowed(context: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun post(context: Context, id: Int, n: android.app.Notification, tag: String? = null) {
        if (!allowed(context)) return
        runCatching { NotificationManagerCompat.from(context).notify(tag, id, n) }
    }

    private fun base(context: Context, channel: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(0xFF2BB3A3.toInt())
        .setContentIntent(openApp(context))

    fun info(context: Context, title: String, text: String) = post(context, ID_INFO,
        base(context, CH_DONE).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())

    fun done(context: Context, title: String, text: String) = post(context, ID_INFO + (title.hashCode() and 0xffff),
        base(context, CH_DONE).setContentTitle(title).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build())

    fun pairing(context: Context, peer: String, pin: String) = post(context, ID_PAIRING,
        base(context, CH_REQUESTS).setContentTitle("$peer wants to pair")
            .setContentText("Enter PIN ${pin.take(3)} ${pin.drop(3)} on $peer")
            .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setTimeoutAfter(120_000).setAutoCancel(true).build())

    fun cancelPairing(context: Context) = NotificationManagerCompat.from(context).cancel(ID_PAIRING)

    fun offer(context: Context, p: OfferPrompt) {
        fun action(accept: Boolean) = PendingIntent.getBroadcast(context, (p.transferId + accept).hashCode(),
            Intent(context, OfferActionReceiver::class.java).setAction(if (accept) OfferActionReceiver.ACCEPT else OfferActionReceiver.DECLINE)
                .putExtra(OfferActionReceiver.EXTRA_ID, p.transferId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val summary = "${Format.count(p.paths.size, "file")} · ${Format.bytes(p.totalSize)}"
        post(context, ID_REQUEST, base(context, CH_REQUESTS)
            .setContentTitle("${p.peerName} wants to send $summary")
            .setContentText(Format.describe(p.paths, p.totalSize))
            .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_CALL)
            .addAction(0, "Decline", action(false))
            .addAction(0, "Accept", action(true))
            .setTimeoutAfter(120_000).setAutoCancel(true).build(), tag = p.transferId)
    }

    private const val ID_REQUEST = 4
    fun cancelOffer(context: Context, transferId: String) = NotificationManagerCompat.from(context).cancel(transferId, ID_REQUEST)

    fun text(context: Context, t: TextPrompt) {
        val copy = PendingIntent.getBroadcast(context, t.id.toInt(),
            Intent(context, OfferActionReceiver::class.java).setAction(OfferActionReceiver.COPY).putExtra(OfferActionReceiver.EXTRA_TEXT, t.text),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        post(context, ID_TEXT, base(context, CH_REQUESTS).setContentTitle("Text from ${t.peerName}").setContentText(t.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(t.text)).addAction(0, "Copy", copy).setAutoCancel(true).build(), tag = t.id.toString())
    }
    private const val ID_TEXT = 5

    /** The foreground service notification: overall progress of running transfers, or "ready to receive". */
    fun service(context: Context, nest: Nest): android.app.Notification {
        val active = nest.transfers.value.filter { it.active }
        val b = base(context, CH_PROGRESS).setOngoing(true).setOnlyAlertOnce(true).setSilent(true)
        if (active.isEmpty()) {
            return b.setContentTitle("Ready to receive").setContentText("Visible to your paired devices as “${nest.identity.name}”").build()
        }
        val total = active.sumOf { it.totalBytes }
        val done = active.sumOf { it.doneBytes }
        val speed = active.sumOf { it.speed }
        val first = active.first()
        val title = if (active.size == 1) (if (first.outgoing) "Sending to ${first.peerName}" else "Receiving from ${first.peerName}")
            else "${active.size} transfers"
        val eta = if (speed > 0) " · " + Format.eta((total - done) / speed) else ""
        val text = if (first.state == TransferState.Waiting && active.size == 1) "Waiting for ${first.peerName} to accept…"
            else "${Format.bytes(done)} of ${Format.bytes(total)} · ${Format.speed(speed)}$eta"
        val pct = if (total > 0) (done * 1000 / total).toInt() else 0
        return b.setContentTitle(title).setContentText(text).setProgress(1000, pct, first.state == TransferState.Waiting).build()
    }
}
