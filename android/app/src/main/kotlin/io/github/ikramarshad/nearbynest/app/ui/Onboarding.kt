package io.github.ikramarshad.nearbynest.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One permission and why it's needed. */
data class PermissionInfo(val permission: String, val title: String, val why: String)

@Composable
fun OnboardingScreen(missing: List<PermissionInfo>, onAllow: () -> Unit, onSkip: () -> Unit) {
    Column(Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(24.dp)) {
        Spacer(Modifier.height(32.dp))
        Text("Welcome to Nearby Nest", fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
        Text("Send files, folders and text between your phones and PCs on the same Wi-Fi. Nothing goes through the internet, " +
            "only devices you pair with a PIN can send to you, and every file is checked to be an exact copy.",
            color = Muted, fontSize = 15.sp, modifier = Modifier.padding(top = 12.dp))
        if (missing.isNotEmpty()) {
            Text("Nearby Nest needs:", fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 28.dp, bottom = 4.dp))
            missing.forEach {
                Text(it.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 12.dp))
                Text(it.why, color = Muted, fontSize = 14.sp)
            }
        }
        Spacer(Modifier.height(32.dp))
        Button(onClick = onAllow, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
            Text(if (missing.isEmpty()) "Get started" else "Allow and continue")
        }
        if (missing.isNotEmpty()) TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) { Text("Not now") }
    }
}
