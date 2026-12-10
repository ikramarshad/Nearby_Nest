package io.github.ikramarshad.nearbynest.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Phone
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikramarshad.nearbynest.app.DeviceUi
import io.github.ikramarshad.nearbynest.app.Format
import io.github.ikramarshad.nearbynest.app.Notice
import io.github.ikramarshad.nearbynest.app.TransferState
import io.github.ikramarshad.nearbynest.app.TransferUi

/** What to send when the app was opened from the share sheet. */
data class Pending(val label: String)

interface HomeActions {
    fun pair(d: DeviceUi)
    fun sendFiles(d: DeviceUi)
    fun sendFolder(d: DeviceUi)
    fun sendText(d: DeviceUi)
    fun sendClipboard(d: DeviceUi)
    fun sendPending(d: DeviceUi)
    fun cancelPending()
    fun unpair(d: DeviceUi)
    fun cancel(t: TransferUi)
    fun resume(t: TransferUi)
    fun open(t: TransferUi)
    fun clearHistory()
    fun rescan()
    fun settings()
    fun setReceiving(on: Boolean)
    fun dismissNotice()
}

@Composable
fun HomeScreen(
    name: String,
    receiving: Boolean,
    banner: String?,
    notice: Notice?,
    devices: List<DeviceUi>,
    busy: Set<String>,
    transfers: List<TransferUi>,
    pending: Pending?,
    a: HomeActions,
) {
    LazyColumn(Modifier.fillMaxSize().background(Bg).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Nearby Nest", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                    Text("Visible as “$name”", color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = a::rescan) { Icon(Icons.Default.Refresh, "Search again", tint = Muted) }
                IconButton(onClick = a::settings) { Icon(Icons.Default.Settings, "Settings", tint = Muted) }
            }
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Ready to receive", fontWeight = FontWeight.Medium)
                        Text(if (receiving) "Paired devices can send to this phone even when the app is closed."
                             else "Off: this phone can receive only while the app is open.", color = Muted, fontSize = 12.5.sp)
                    }
                    Switch(checked = receiving, onCheckedChange = a::setReceiving,
                        colors = SwitchDefaults.colors(checkedTrackColor = Accent, checkedThumbColor = Color(0xFF0D1F1D)))
                }
            }
        }
        if (banner != null) item { Banner(banner, Warn) }
        if (notice != null) item {
            Card(colors = CardDefaults.cardColors(containerColor = Surface), border = BorderStroke(1.dp, if (notice.error) Danger else Accent),
                shape = RoundedCornerShape(12.dp)) {
                Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(notice.text, Modifier.weight(1f), fontSize = 14.sp)
                    TextButton(onClick = a::dismissNotice) { Text("OK") }
                }
            }
        }
        if (pending != null) item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1F2E2C)), border = BorderStroke(1.dp, Accent), shape = RoundedCornerShape(12.dp)) {
                Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Send ${pending.label}", fontWeight = FontWeight.Medium)
                        Text("Tap a paired device below.", color = Muted, fontSize = 12.5.sp)
                    }
                    TextButton(onClick = a::cancelPending) { Text("Cancel") }
                }
            }
        }
        item { Section("DEVICES") }
        if (devices.isEmpty()) item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Accent)
                Spacer(Modifier.width(12.dp))
                Text("Looking for devices… Open Nearby Nest on your PC or another phone on the same Wi-Fi.", color = Muted, fontSize = 14.sp)
            }
        }
        items(devices, key = { "d-" + it.id }) { d -> DeviceCard(d, d.id in busy, pending != null, a) }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Section("TRANSFERS", Modifier.weight(1f))
                if (transfers.any { !it.active }) TextButton(onClick = a::clearHistory) { Text("Clear history", fontSize = 13.sp) }
            }
        }
        if (transfers.isEmpty()) item { Text("Nothing yet. Pair a device, then tap it to send files.", color = Muted, fontSize = 14.sp) }
        items(transfers, key = { "t-" + it.id }) { t -> TransferCard(t, a) }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun Section(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier.padding(top = 10.dp, bottom = 2.dp), color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

@Composable
fun Banner(text: String, color: Color) {
    Card(colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.12f)), border = BorderStroke(1.dp, color), shape = RoundedCornerShape(12.dp)) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Warning, null, tint = color, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(text, color = color, fontSize = 13.5.sp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceCard(d: DeviceUi, busy: Boolean, sharing: Boolean, a: HomeActions) {
    var menu by remember { mutableStateOf(false) }
    val subtitle = when {
        d.identityChanged -> "Identity changed · unpair and pair again"
        d.paired && d.online -> "Paired · nearby"
        d.paired -> "Paired · not on this network right now"
        else -> "Nearby · not paired"
    }
    val primary = {
        when {
            !d.paired -> a.pair(d)
            sharing -> a.sendPending(d)
            else -> menu = true
        }
    }
    Box {
        Card(
            colors = CardDefaults.cardColors(containerColor = Surface),
            border = BorderStroke(1.dp, if (sharing && d.canSend) Accent else Color(0xFF33383E)),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().alpha(if (d.online) 1f else 0.6f)
                .combinedClickable(onClick = primary, onLongClick = { if (d.paired) menu = true }),
        ) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).background(Surface2, CircleShape), contentAlignment = Alignment.Center) {
                    Text(if (d.type == "pc") "PC" else if (d.type == "tablet") "Tab" else "", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Accent)
                    if (d.type != "pc" && d.type != "tablet") Icon(Icons.Default.Phone, null, tint = Accent, modifier = Modifier.size(20.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, color = if (d.identityChanged) Danger else Muted, fontSize = 12.5.sp)
                }
                if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Accent)
                else if (!d.paired) OutlinedButton(onClick = { a.pair(d) }, enabled = d.online) { Text("Pair") }
                else Button(onClick = primary, enabled = d.canSend, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                    Text(if (sharing) "Send here" else "Send")
                }
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Send files") }, onClick = { menu = false; a.sendFiles(d) }, enabled = d.canSend)
            DropdownMenuItem(text = { Text("Send a folder") }, onClick = { menu = false; a.sendFolder(d) }, enabled = d.canSend)
            DropdownMenuItem(text = { Text("Send text") }, onClick = { menu = false; a.sendText(d) }, enabled = d.canSend)
            DropdownMenuItem(text = { Text("Send clipboard") }, onClick = { menu = false; a.sendClipboard(d) }, enabled = d.canSend)
            DropdownMenuItem(text = { Text("Unpair", color = Danger) }, onClick = { menu = false; a.unpair(d) })
        }
    }
}

@Composable
private fun TransferCard(t: TransferUi, a: HomeActions) {
    var expanded by rememberSaveable(t.id) { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.ArrowForward, if (t.outgoing) "Sent" else "Received", tint = Accent,
                    modifier = Modifier.size(18.dp).rotate(if (t.outgoing) -45f else 135f))
                Spacer(Modifier.width(8.dp))
                Text((if (t.outgoing) "To " else "From ") + t.peerName, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (t.state == TransferState.Complete) Icon(Icons.Default.Check, "Verified", tint = Ok, modifier = Modifier.size(18.dp))
            }
            Text(t.title, fontSize = 14.sp, modifier = Modifier.padding(top = 2.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (t.active) {
                LinearProgressIndicator(progress = { t.progress }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).height(6.dp),
                    color = Accent, trackColor = Surface2, drawStopIndicator = {})
            }
            Text(status(t), color = when (t.state) {
                TransferState.Failed -> Danger
                TransferState.Paused -> Warn
                else -> Muted
            }, fontSize = 12.5.sp, modifier = Modifier.padding(top = 2.dp))
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                TextButton(onClick = { expanded = !expanded }, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
                    Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, null, tint = Muted)
                    Text("Files", color = Muted, fontSize = 13.sp)
                }
                Spacer(Modifier.weight(1f))
                if (!t.outgoing && t.files.any { it.location != null }) TextButton(onClick = { a.open(t) }) { Text("Open") }
                if (t.outgoing && t.state == TransferState.Paused) TextButton(onClick = { a.resume(t) }) { Text("Resume") }
                if (t.active || t.state == TransferState.Paused) TextButton(onClick = { a.cancel(t) }) { Text("Cancel", color = Danger) }
            }
            if (expanded) Column {
                t.files.take(200).forEach { f ->
                    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(20.dp)) { if (f.done) Icon(Icons.Default.Check, "SHA-256 verified", tint = Ok, modifier = Modifier.size(14.dp)) }
                        Text(f.path, fontSize = 12.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(Format.bytes(f.size), color = Muted, fontSize = 12.sp)
                    }
                }
                if (t.files.size > 200) Text("… and ${t.files.size - 200} more", color = Muted, fontSize = 12.sp)
            }
        }
    }
}

private fun status(t: TransferUi): String = when (t.state) {
    TransferState.Waiting -> if (t.outgoing) "Waiting for ${t.peerName} to accept…" else "Starting…"
    TransferState.Transferring -> buildString {
        append("${Format.bytes(t.doneBytes)} of ${Format.bytes(t.totalBytes)} · ${Format.speed(t.speed)}")
        if (t.speed > 0) Format.eta((t.totalBytes - t.doneBytes) / t.speed).takeIf { it.isNotEmpty() }?.let { append(" · $it") }
        append(" · ${t.verifiedCount}/${t.files.size} verified")
    }
    TransferState.Complete -> if (t.outgoing) "Delivered and verified · ${when_(t)}" else "Received and verified · ${when_(t)}"
    TransferState.Paused -> if (t.outgoing) "Interrupted: ${t.error}. You can resume." else "Interrupted: ${t.error}. It resumes when ${t.peerName} retries."
    TransferState.Failed -> "Failed: ${t.error}"
    TransferState.Declined -> if (t.outgoing) "${t.peerName} declined" else "Declined"
    TransferState.Cancelled -> "Cancelled"
}

private fun when_(t: TransferUi): String =
    java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(t.startedAt))
