package io.github.ikramarshad.nearbynest.app

import io.github.ikramarshad.nearbynest.core.net.PairingException
import io.github.ikramarshad.nearbynest.core.protocol.Decline
import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

/** Sentences a person can act on. */
object Errors {
    fun unreachable(peer: String) = "Can't reach $peer. Make sure it's on the same Wi-Fi network and Nearby Nest is open on it."

    fun describe(e: Throwable, peer: String): String = when (e) {
        is PairingException -> pairing(e.reason, peer)
        is ProtocolException -> when (e.code) {
            ErrorCodes.INCOMPATIBLE_VERSION -> "$peer runs a version of Nearby Nest that can't talk to this one. Update both apps."
            ErrorCodes.IDENTITY_CHANGED -> "$peer now shows a different security identity than when you paired (it may have been reinstalled). Unpair it and pair again."
            ErrorCodes.NOT_PAIRED -> "$peer no longer trusts this device. Pair again."
            ErrorCodes.DISK_FULL -> "$peer is out of storage."
            ErrorCodes.PERMISSION_DENIED -> "$peer couldn't save the files (permission denied)."
            else -> e.message ?: e.code
        }
        is ConnectException, is NoRouteToHostException, is SocketTimeoutException -> unreachable(peer)
        is SSLException -> "The secure connection to $peer failed. Try again."
        is SecurityException -> "Android denied access to a file. Pick it again."
        is IOException -> if (isDiskFull(e)) "This device is out of storage." else unreachable(peer)
        else -> e.message ?: e.javaClass.simpleName
    }

    fun isDiskFull(e: Throwable) = (e.message ?: "").let { it.contains("No space", true) || it.contains("ENOSPC") || it.contains("disk_full") }

    fun pairing(reason: String, peer: String) = when (reason) {
        PairingException.WRONG_PIN -> "Wrong PIN. Check the 6 digits shown on $peer and try again."
        PairingException.PIN_EXPIRED -> "The PIN expired or was entered wrong too many times. Start pairing again to get a new one on $peer."
        PairingException.MITM -> "Pairing stopped: the connection doesn't match the devices that agreed on the PIN. Someone may be interfering. Try again on a network you trust."
        PairingException.REFUSED -> "$peer refused to pair."
        PairingException.CANCELLED -> "Pairing was cancelled."
        else -> reason
    }

    fun decline(reason: String, peer: String) = when (reason) {
        Decline.DISK_FULL -> "$peer doesn't have enough free space."
        Decline.BUSY -> "$peer is busy or not receiving right now."
        Decline.TOO_LARGE -> "$peer can't take that many files at once."
        else -> "$peer declined."
    }

    fun receiveFailure(reason: String) = when {
        reason == ErrorCodes.DISK_FULL || reason == "disk_full" -> "this device is out of storage"
        reason == ErrorCodes.PERMISSION_DENIED || reason.startsWith("permission_denied") -> "Android denied saving to Downloads"
        reason.startsWith("connection lost") -> "the connection dropped"
        else -> reason
    }
}
