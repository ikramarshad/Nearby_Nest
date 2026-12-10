package io.github.ikramarshad.nearbynest.app

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast

/** Buttons on notifications: accept or decline an incoming transfer, copy received text. */
class OfferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACCEPT, DECLINE -> {
                val id = intent.getStringExtra(EXTRA_ID) ?: return
                context.nest.decideOffer(id, intent.action == ACCEPT)
                Notifications.cancelOffer(context, id)
            }
            COPY -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: return
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm.setPrimaryClip(ClipData.newPlainText("Nearby Nest", text))
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        const val ACCEPT = "io.github.ikramarshad.nearbynest.ACCEPT"
        const val DECLINE = "io.github.ikramarshad.nearbynest.DECLINE"
        const val COPY = "io.github.ikramarshad.nearbynest.COPY"
        const val EXTRA_ID = "id"
        const val EXTRA_TEXT = "text"
    }
}
