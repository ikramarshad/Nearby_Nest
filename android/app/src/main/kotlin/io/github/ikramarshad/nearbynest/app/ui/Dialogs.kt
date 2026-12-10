package io.github.ikramarshad.nearbynest.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ikramarshad.nearbynest.app.Format
import io.github.ikramarshad.nearbynest.app.OfferPrompt
import io.github.ikramarshad.nearbynest.app.PinShown
import io.github.ikramarshad.nearbynest.app.TextPrompt
import kotlinx.coroutines.delay

/** Type the PIN shown on the other device. Any keyboard's digits become ASCII. */
@Composable
fun PinEntryDialog(peer: String, onDone: (String?) -> Unit) {
    var pin by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        containerColor = Surface,
        title = { Text("Enter the PIN shown on $peer") },
        text = {
            Column {
                Text("A 6-digit PIN is now on its screen. It proves both devices are yours and protects against eavesdroppers.", color = Muted, fontSize = 14.sp)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { v -> pin = v.filter { it.isDigit() }.map { Character.forDigit(Character.digit(it, 10), 10) }.joinToString("").take(6) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    textStyle = TextStyle(fontSize = 28.sp, fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center, letterSpacing = 6.sp),
                    modifier = Modifier.fillMaxWidth().padding(top = 16.dp).focusRequester(focus),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onDone(pin) }, enabled = pin.length == 6) { Text("Pair") } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } },
    )
}

/** Shown when another device asks to pair: the PIN to type there. */
@Composable
fun PinShownDialog(p: PinShown, onClose: () -> Unit) {
    var left by remember(p.pin) { mutableLongStateOf((p.expiresAt - System.currentTimeMillis()) / 1000) }
    LaunchedEffect(p.pin) {
        while (left > 0) { delay(1000); left = (p.expiresAt - System.currentTimeMillis()) / 1000 }
        onClose()
    }
    AlertDialog(
        onDismissRequest = {},
        containerColor = Surface,
        title = { Text("${p.peerName} wants to pair") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text("Type this PIN on ${p.peerName}. Only pair with devices you own or trust.", color = Muted, fontSize = 14.sp)
                Text("${p.pin.take(3)} ${p.pin.drop(3)}", fontSize = 44.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
                    color = Accent, modifier = Modifier.padding(vertical = 16.dp))
                if (p.wrongPin) Text("A wrong PIN was entered. Try again on the other device.", color = Danger, fontSize = 13.sp, textAlign = TextAlign.Center)
                else Text("Expires in $left s", color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}

@Composable
fun OfferDialog(p: OfferPrompt, saveTo: String, onDecide: (accept: Boolean, always: Boolean) -> Unit) {
    var always by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {},
        containerColor = Surface,
        title = { Text("${p.peerName} wants to send you files") },
        text = {
            Column {
                Text(Format.describe(p.paths, p.totalSize), fontWeight = FontWeight.Medium)
                Text("${Format.count(p.paths.size, "file")} · ${Format.bytes(p.totalSize)}", color = Muted, fontSize = 13.sp)
                Column(Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                    p.paths.take(50).forEach { Text(it, color = Muted, fontSize = 12.5.sp, maxLines = 1) }
                    if (p.paths.size > 50) Text("… and ${p.paths.size - 50} more", color = Muted, fontSize = 12.5.sp)
                }
                Text("Saves to $saveTo. Nothing is overwritten.", color = Muted, fontSize = 12.5.sp)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Checkbox(checked = always, onCheckedChange = { always = it }, colors = CheckboxDefaults.colors(checkedColor = Accent))
                    Text("Always accept from ${p.peerName}", fontSize = 14.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = { onDecide(true, always) }) { Text("Accept") } },
        dismissButton = { TextButton(onClick = { onDecide(false, false) }) { Text("Decline") } },
    )
}

@Composable
fun TextReceivedDialog(t: TextPrompt, onCopy: () -> Unit, onOpenLink: ((String) -> Unit)?, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Surface,
        title = { Text("Text from ${t.peerName}") },
        text = {
            SelectionContainer(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) { Text(t.text, fontSize = 15.sp) }
        },
        confirmButton = {
            Row {
                if (onOpenLink != null) TextButton(onClick = { onOpenLink(t.text.trim()); onClose() }) { Text("Open link") }
                TextButton(onClick = { onCopy(); onClose() }) { Text("Copy") }
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

@Composable
fun SendTextDialog(peer: String, initial: String, onDone: (String?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        containerColor = Surface,
        title = { Text("Send text to $peer") },
        text = {
            OutlinedTextField(value = text, onValueChange = { text = it }, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Paste a link, a code or a note") })
        },
        confirmButton = { TextButton(onClick = { onDone(text) }, enabled = text.isNotEmpty()) { Text("Send") } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } },
    )
}

@Composable
fun ConfirmDialog(title: String, text: String, action: String, onDone: (Boolean) -> Unit) {
    AlertDialog(
        onDismissRequest = { onDone(false) },
        containerColor = Surface,
        title = { Text(title) },
        text = { Text(text, color = Muted) },
        confirmButton = { TextButton(onClick = { onDone(true) }) { Text(action, color = Danger) } },
        dismissButton = { TextButton(onClick = { onDone(false) }) { Text("Cancel") } },
    )
}
