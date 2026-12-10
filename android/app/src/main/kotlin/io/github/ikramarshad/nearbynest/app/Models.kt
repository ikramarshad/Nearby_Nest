package io.github.ikramarshad.nearbynest.app

import io.github.ikramarshad.nearbynest.core.discovery.NearbyDevice
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import java.util.concurrent.CompletableFuture
import kotlinx.serialization.Serializable

/** A device card: nearby, paired, or both. */
data class DeviceUi(val id: String, val seen: NearbyDevice?, val trusted: TrustedDevice?) {
    val name: String get() = seen?.name ?: trusted?.name ?: "Device"
    val type: String get() = seen?.deviceType ?: trusted?.deviceType ?: "phone"
    val online: Boolean get() = seen != null
    val paired: Boolean get() = trusted != null
    /** The device on the network shows a different certificate than the one we paired with. */
    val identityChanged: Boolean get() = trusted != null && seen != null && seen.fingerprintPrefix.isNotEmpty() &&
        !trusted.fingerprint.startsWith(seen.fingerprintPrefix, ignoreCase = true)
    val canSend: Boolean get() = paired && online && !identityChanged
}

enum class TransferState { Waiting, Transferring, Complete, Failed, Paused, Declined, Cancelled }

@Serializable
data class FileUi(val index: Int, val path: String, val size: Long, val done: Boolean = false, val location: String? = null)

@Serializable
data class TransferUi(
    val id: String,
    val outgoing: Boolean,
    val peerId: String,
    val peerName: String,
    val files: List<FileUi>,
    val startedAt: Long = System.currentTimeMillis(),
    val state: TransferState = TransferState.Waiting,
    val doneBytes: Long = 0,
    val speed: Double = 0.0,
    val error: String? = null,
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    val verifiedCount: Int get() = files.count { it.done }
    val progress: Float get() = if (totalBytes == 0L) (if (state == TransferState.Complete) 1f else 0f) else (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
    val active: Boolean get() = state == TransferState.Waiting || state == TransferState.Transferring
    val title: String get() = Format.describe(files.map { it.path }, totalBytes)
}

class PinRequest(val peerName: String, val answer: CompletableFuture<String?> = CompletableFuture())
data class PinShown(val peerId: String, val peerName: String, val pin: String, val expiresAt: Long, val wrongPin: Boolean = false)
class OfferPrompt(val transferId: String, val peerId: String, val peerName: String, val paths: List<String>, val totalSize: Long,
                  val answer: CompletableFuture<Boolean> = CompletableFuture())
data class TextPrompt(val id: Long, val peerName: String, val text: String)
data class Notice(val text: String, val error: Boolean = false, val id: Long = System.nanoTime())

object Format {
    fun bytes(b: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var v = b.toDouble()
        var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return if (i == 0) "$b B" else String.format(java.util.Locale.US, if (v >= 100) "%.0f %s" else "%.1f %s", v, units[i])
    }

    fun speed(bps: Double) = bytes(bps.toLong()) + "/s"

    fun eta(seconds: Double): String {
        if (seconds < 1 || seconds.isInfinite() || seconds.isNaN()) return ""
        val s = seconds.toLong()
        return when {
            s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min left"
            s >= 60 -> "${s / 60} min ${s % 60} s left"
            else -> "$s s left"
        }
    }

    fun count(n: Int, one: String) = if (n == 1) "1 $one" else "$n ${one}s"

    fun describe(paths: List<String>, total: Long): String {
        if (paths.isEmpty()) return "Nothing"
        val tops = paths.map { it.substringBefore('/') }.distinct()
        val name = if (tops.size == 1) tops[0] else "${tops[0]} and ${tops.size - 1} more"
        return if (paths.size == 1) "$name · ${bytes(total)}" else "$name · ${count(paths.size, "file")} · ${bytes(total)}"
    }
}
