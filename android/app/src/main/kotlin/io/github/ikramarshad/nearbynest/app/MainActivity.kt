package io.github.ikramarshad.nearbynest.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.ikramarshad.nearbynest.app.platform.ReceiveStores
import io.github.ikramarshad.nearbynest.app.ui.Accent
import io.github.ikramarshad.nearbynest.app.ui.Bg
import io.github.ikramarshad.nearbynest.app.ui.ConfirmDialog
import io.github.ikramarshad.nearbynest.app.ui.HomeActions
import io.github.ikramarshad.nearbynest.app.ui.HomeScreen
import io.github.ikramarshad.nearbynest.app.ui.NestTheme
import io.github.ikramarshad.nearbynest.app.ui.OfferDialog
import io.github.ikramarshad.nearbynest.app.ui.OnboardingScreen
import io.github.ikramarshad.nearbynest.app.ui.Pending
import io.github.ikramarshad.nearbynest.app.ui.PermissionInfo
import io.github.ikramarshad.nearbynest.app.ui.PinEntryDialog
import io.github.ikramarshad.nearbynest.app.ui.PinShownDialog
import io.github.ikramarshad.nearbynest.app.ui.SendTextDialog
import io.github.ikramarshad.nearbynest.app.ui.SettingsLinks
import io.github.ikramarshad.nearbynest.app.ui.SettingsScreen
import io.github.ikramarshad.nearbynest.app.ui.TextReceivedDialog

class MainActivity : ComponentActivity() {
    /** Files or text shared into the app, waiting for the user to pick a device. */
    private var pendingUris by mutableStateOf<List<Uri>>(emptyList())
    private var pendingText by mutableStateOf<String?>(null)
    private var showSettings by mutableStateOf(false)
    private var onboarding by mutableStateOf(false)
    private var textTarget by mutableStateOf<DeviceUi?>(null)
    private var textInitial = ""
    private var unpairTarget by mutableStateOf<DeviceUi?>(null)
    private var pickTarget: DeviceUi? = null

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val d = pickTarget ?: return@registerForActivityResult
        if (uris.isNotEmpty()) nest.sendUris(d, uris)
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val d = pickTarget ?: return@registerForActivityResult
        if (uri != null) nest.sendTree(d, uri)
    }
    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        finishOnboarding()
    }

    private val permissions: List<PermissionInfo> by lazy {
        buildList {
            if (Build.VERSION.SDK_INT >= 33) {
                add(PermissionInfo(Manifest.permission.POST_NOTIFICATIONS, "Notifications",
                    "To show transfer progress, incoming requests and pairing PINs, also with the screen off."))
                add(PermissionInfo(Manifest.permission.NEARBY_WIFI_DEVICES, "Nearby Wi-Fi devices",
                    "To find your PC and phones on this Wi-Fi network. Nearby Nest never uses it for location."))
            }
            if (Build.VERSION.SDK_INT <= 28) add(PermissionInfo(Manifest.permission.WRITE_EXTERNAL_STORAGE, "Storage",
                "To save received files in Downloads/NearbyNest."))
        }
    }

    private fun missingPermissions() = permissions.filter { ContextCompat.checkSelfPermission(this, it.permission) != PackageManager.PERMISSION_GRANTED }

    private fun finishOnboarding() {
        getSharedPreferences("settings", MODE_PRIVATE).edit().putBoolean("onboarded", true).apply()
        onboarding = false
        Extras.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        onboarding = !getSharedPreferences("settings", MODE_PRIVATE).getBoolean("onboarded", false)
        handleShare(intent)
        if (!onboarding) Extras.start(this)
        val nest = nest
        setContent {
            NestTheme {
                val started by nest.started.collectAsStateWithLifecycle()
                val name by nest.name.collectAsStateWithLifecycle()
                Box(Modifier.fillMaxSize().background(Bg).safeDrawingPadding()) {
                    when {
                        onboarding -> OnboardingScreen(missingPermissions(),
                            onAllow = { val m = missingPermissions(); if (m.isEmpty()) finishOnboarding() else askPermissions.launch(m.map { it.permission }.toTypedArray()) },
                            onSkip = ::finishOnboarding)
                        !started -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Accent) }
                        showSettings -> {
                            BackHandler { showSettings = false }
                            val trusted by nest.trust.devices.collectAsStateWithLifecycle()
                            val lastSeen by nest.trust.lastSeen.collectAsStateWithLifecycle()
                            val devices by nest.devices.collectAsStateWithLifecycle()
                            val privacyChoices by Extras.privacyChoices.collectAsStateWithLifecycle()
                            SettingsScreen(
                                name = name, fingerprint = nest.identity.fingerprint, saveFolder = ReceiveStores.displayFolder,
                                version = nest.identity.appVersion, trusted = trusted,
                                onlineIds = devices.filter { it.online }.map { it.id }.toSet(), lastSeen = lastSeen,
                                links = SettingsLinks(
                                    privacyPolicy = { open(Extras.privacyPolicyUrl ?: Links.PRIVACY) },
                                    website = { open(Links.SITE) },
                                    licenses = { open(Links.LICENSES) },
                                    privacyChoices = if (privacyChoices) ({ Extras.showPrivacyChoices(this@MainActivity) }) else null,
                                    privacyNote = Extras.privacyNote,
                                ),
                                onRename = nest::rename,
                                onAutoAccept = nest::setAutoAccept,
                                onUnpair = { t -> nest.unpair(nest.devices.value.firstOrNull { it.id == t.id } ?: DeviceUi(t.id, null, t)) },
                                onRemoveOffline = { nest.removeOffline() },
                                onBack = { showSettings = false },
                            )
                        }
                        else -> Home()
                    }
                    if (started) Prompts()
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Home() {
        val n = nest
        val devices by n.devices.collectAsStateWithLifecycle()
        val transfers by n.transfers.collectAsStateWithLifecycle()
        val receiving by n.receiving.collectAsStateWithLifecycle()
        val banner by n.banner.collectAsStateWithLifecycle()
        val notice by n.notice.collectAsStateWithLifecycle()
        val busy by n.busyDevices.collectAsStateWithLifecycle()
        val pending = when {
            pendingUris.isNotEmpty() -> Pending(if (pendingUris.size == 1) "1 file" else "${pendingUris.size} files")
            pendingText != null -> Pending("text")
            else -> null
        }
        val name by n.name.collectAsStateWithLifecycle()
        NotifyFinished(transfers)
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f)) { HomeScreen(name, receiving, banner, notice, devices, busy, transfers, pending, actions) }
            Extras.BottomBar()
        }
    }

    /** Ids of transfers already finished when we last looked, so only new completions count. */
    private var finishedIds: Set<String>? = null

    @androidx.compose.runtime.Composable
    private fun NotifyFinished(transfers: List<TransferUi>) {
        LaunchedEffect(transfers) {
            val done = transfers.filter { it.state == TransferState.Complete }.map { it.id }.toSet()
            val before = finishedIds
            finishedIds = done
            if (before == null || (done - before).isEmpty()) return@LaunchedEffect
            val n = nest
            val busy = n.hasActiveTransfers() || n.offers.value.isNotEmpty() || n.pinRequest.value != null ||
                n.pinShown.value != null || n.texts.value.isNotEmpty() || !n.inForeground
            Extras.onTransferFinished(this@MainActivity, busy)
        }
    }

    @androidx.compose.runtime.Composable
    private fun Prompts() {
        val n = nest
        val pinReq by n.pinRequest.collectAsStateWithLifecycle()
        val pinShown by n.pinShown.collectAsStateWithLifecycle()
        val offers by n.offers.collectAsStateWithLifecycle()
        val texts by n.texts.collectAsStateWithLifecycle()
        pinReq?.let { r -> PinEntryDialog(r.peerName) { r.answer.complete(it); n.pinRequest.value = null } }
        pinShown?.let { PinShownDialog(it) { n.dismissPin() } }
        offers.firstOrNull()?.let { p -> OfferDialog(p, ReceiveStores.displayFolder) { ok, always -> n.decideOffer(p.transferId, ok, always) } }
        texts.firstOrNull()?.let { t ->
            val link = t.text.trim().takeIf { (it.startsWith("http://") || it.startsWith("https://")) && !it.contains(' ') }
            TextReceivedDialog(t, onCopy = { copy(t.text) }, onOpenLink = link?.let { { url: String -> open(url) } }, onClose = { n.dismissText(t.id) })
        }
        textTarget?.let { d -> SendTextDialog(d.name, textInitial) { text -> textTarget = null; if (!text.isNullOrEmpty()) n.sendText(d, text) } }
        unpairTarget?.let { d ->
            ConfirmDialog("Unpair ${d.name}?", "It won't be able to send to this phone until you pair again.", "Unpair") { ok ->
                if (ok) n.unpair(d)
                unpairTarget = null
            }
        }
    }

    private val actions = object : HomeActions {
        override fun pair(d: DeviceUi) = nest.pair(d)
        override fun sendFiles(d: DeviceUi) { pickTarget = d; pickFiles.launch(arrayOf("*/*")) }
        override fun sendFolder(d: DeviceUi) { pickTarget = d; pickFolder.launch(null) }
        override fun sendText(d: DeviceUi) { textInitial = ""; textTarget = d }
        override fun sendClipboard(d: DeviceUi) {
            val clip = getSystemService(ClipboardManager::class.java).primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString()
            if (text.isNullOrEmpty()) nest.say("The clipboard is empty.", true) else nest.sendText(d, text)
        }
        override fun sendPending(d: DeviceUi) {
            val uris = pendingUris
            val text = pendingText
            pendingUris = emptyList(); pendingText = null
            if (uris.isNotEmpty()) nest.sendUris(d, uris)
            else if (text != null) { textInitial = text; textTarget = d }
        }
        override fun cancelPending() { pendingUris = emptyList(); pendingText = null }
        override fun unpair(d: DeviceUi) { unpairTarget = d }
        override fun cancel(t: TransferUi) = nest.cancel(t)
        override fun resume(t: TransferUi) = nest.resume(t)
        override fun open(t: TransferUi) = openDownloads()
        override fun clearHistory() = nest.clearHistory()
        override fun rescan() = nest.rescan()
        override fun settings() { showSettings = true }
        override fun setReceiving(on: Boolean) {
            if (on && Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                askPermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
            }
            nest.setReceiving(on)
        }
        override fun dismissNotice() { nest.notice.value = null }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** ACTION_SEND / ACTION_SEND_MULTIPLE from other apps' share sheets. */
    @Suppress("DEPRECATION")
    private fun handleShare(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                          else intent.getParcelableExtra(Intent.EXTRA_STREAM)
                if (uri != null) { pendingUris = listOf(uri); pendingText = null }
                else intent.getStringExtra(Intent.EXTRA_TEXT)?.let { pendingText = it; pendingUris = emptyList() }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                           else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                if (!list.isNullOrEmpty()) { pendingUris = list.toList(); pendingText = null }
            }
            else -> return
        }
        showSettings = false
        setIntent(Intent(this, MainActivity::class.java))
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Nearby Nest", text))
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun open(url: String) = runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }

    private fun openDownloads() {
        runCatching { startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { nest.say("Open your Files app and look in ${ReceiveStores.displayFolder}.") }
    }
}
