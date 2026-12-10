package io.github.ikramarshad.nearbynest.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingsScreen(
    name: String,
    fingerprint: String,
    saveFolder: String,
    version: String,
    trusted: List<TrustedDevice>,
    onRename: (String) -> Unit,
    onAutoAccept: (String, Boolean) -> Unit,
    onUnpair: (TrustedDevice) -> Unit,
    onBack: () -> Unit,
) {
    var newName by remember(name) { mutableStateOf(name) }
    var confirm by remember { mutableStateOf<TrustedDevice?>(null) }
    Column(Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back") }
            Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
        }
        Label("THIS PHONE")
        OutlinedTextField(value = newName, onValueChange = { newName = it.take(40) }, singleLine = true, label = { Text("Name other devices see") },
            modifier = Modifier.fillMaxWidth())
        if (newName.trim() != name && newName.isNotBlank()) TextButton(onClick = { onRename(newName) }) { Text("Save name") }
        Label("SAVING")
        Text("Received files go to $saveFolder. Nothing is overwritten; duplicates get “ (1)”.", color = Muted, fontSize = 14.sp)
        Label("PAIRED DEVICES")
        if (trusted.isEmpty()) Text("None yet.", color = Muted, fontSize = 14.sp)
        trusted.forEach { t ->
            Card(colors = CardDefaults.cardColors(containerColor = Surface), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(t.name, fontWeight = FontWeight.SemiBold)
                            Text("Paired ${DateFormat.getDateInstance().format(Date(t.pairedAt))} · ${group(t.fingerprint.take(16))}", color = Muted, fontSize = 12.sp)
                        }
                        TextButton(onClick = { confirm = t }) { Text("Unpair", color = Danger) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Accept files automatically", modifier = Modifier.weight(1f), fontSize = 14.sp)
                        Switch(checked = t.autoAccept, onCheckedChange = { onAutoAccept(t.id, it) },
                            colors = SwitchDefaults.colors(checkedTrackColor = Accent, checkedThumbColor = Color(0xFF0D1F1D)))
                    }
                }
            }
        }
        Label("SECURITY")
        Text("Devices pair with a 6-digit PIN (SRP), then talk only over TLS with the certificate that was paired. " +
            "This phone's fingerprint: ${group(fingerprint.take(32))}", color = Muted, fontSize = 13.sp)
        Label("ABOUT")
        Text("Nearby Nest $version · MIT License · © 2026 Ikram Arshad (Schatz)", color = Muted, fontSize = 13.sp)
        Spacer(Modifier.height(24.dp))
    }
    confirm?.let { t ->
        ConfirmDialog("Unpair ${t.name}?", "It won't be able to send to this phone until you pair again.", "Unpair") { ok ->
            if (ok) onUnpair(t)
            confirm = null
        }
    }
}

@Composable
private fun Label(text: String) = Text(text, Modifier.padding(top = 22.dp, bottom = 8.dp), color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)

private fun group(hex: String) = hex.chunked(4).joinToString(" ")
