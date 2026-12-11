package io.github.ikramarshad.nearbynest.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import io.github.ikramarshad.nearbynest.app.platform.AndroidIdentity
import io.github.ikramarshad.nearbynest.app.platform.JsonTrustStore
import io.github.ikramarshad.nearbynest.app.platform.MediaStoreReceiveStore
import io.github.ikramarshad.nearbynest.app.platform.NsdDiscovery
import io.github.ikramarshad.nearbynest.app.platform.ReceiveStores
import io.github.ikramarshad.nearbynest.app.platform.SendItems
import io.github.ikramarshad.nearbynest.core.discovery.Beacon
import io.github.ikramarshad.nearbynest.core.discovery.DeviceTable
import io.github.ikramarshad.nearbynest.core.discovery.NearbyDevice
import io.github.ikramarshad.nearbynest.core.discovery.UdpDiscovery
import io.github.ikramarshad.nearbynest.core.net.NestClient
import io.github.ikramarshad.nearbynest.core.net.NestServer
import io.github.ikramarshad.nearbynest.core.net.PairingException
import io.github.ikramarshad.nearbynest.core.net.ServerListener
import io.github.ikramarshad.nearbynest.core.net.TrustedDevice
import io.github.ikramarshad.nearbynest.core.protocol.Decline
import io.github.ikramarshad.nearbynest.core.protocol.ErrorCodes
import io.github.ikramarshad.nearbynest.core.protocol.Hello
import io.github.ikramarshad.nearbynest.core.protocol.Offer
import io.github.ikramarshad.nearbynest.core.protocol.Protocol
import io.github.ikramarshad.nearbynest.core.protocol.ProtocolException
import io.github.ikramarshad.nearbynest.core.transfer.ReceiveStore
import io.github.ikramarshad.nearbynest.core.transfer.SendItem
import io.github.ikramarshad.nearbynest.core.transfer.SendListener
import io.github.ikramarshad.nearbynest.core.transfer.SendSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The app's engine: identity, paired devices, the server, discovery and the transfer list.
 * Network callbacks arrive on background threads; state is published through StateFlows.
 */
class Nest(private val context: Context) : ServerListener {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "nn-work").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nn-timer").apply { isDaemon = true } }

    lateinit var identity: AndroidIdentity; private set
    lateinit var trust: JsonTrustStore; private set
    private lateinit var store: ReceiveStore
    private lateinit var client: NestClient
    private var server: NestServer? = null
    private val table = DeviceTable(6_500)
    private var udp: UdpDiscovery? = null
    private var nsd: NsdDiscovery? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var browsing = false

    val devices = MutableStateFlow<List<DeviceUi>>(emptyList())
    val transfers = MutableStateFlow<List<TransferUi>>(emptyList())
    val pinRequest = MutableStateFlow<PinRequest?>(null)
    val pinShown = MutableStateFlow<PinShown?>(null)
    val offers = MutableStateFlow<List<OfferPrompt>>(emptyList())
    val texts = MutableStateFlow<List<TextPrompt>>(emptyList())
    val notice = MutableStateFlow<Notice?>(null)
    val banner = MutableStateFlow<String?>(null)
    val busyDevices = MutableStateFlow<Set<String>>(emptySet())
    private val _receiving = MutableStateFlow(prefs.getBoolean("receiving", false))
    /** "Ready to receive": stay reachable with the app in the background (foreground service). */
    val receiving: StateFlow<Boolean> = _receiving
    val started = MutableStateFlow(false)
    /** This device's display name. */
    val name = MutableStateFlow("")

    private val sessions = ConcurrentHashMap<String, SendSession>()
    private val sendItems = ConcurrentHashMap<String, List<SendItem>>()
    private val textIds = AtomicLong()
    @Volatile var inForeground = false; private set

    fun start() {
        if (started.value) return
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "1.0.0"
        identity = AndroidIdentity.loadOrCreate(context, version)
        name.value = identity.name
        trust = JsonTrustStore(File(context.filesDir, "trusted.json"))
        store = ReceiveStores.create(context)
        if (android.os.Build.VERSION.SDK_INT >= 29) (store as? MediaStoreReceiveStore)?.let { s -> runCatching { s.cleanup() } }
        client = NestClient(identity, trust)
        transfers.value = loadHistory()
        server = NestServer(identity, trust, store, this, Protocol.DEFAULT_TCP_PORT).start()
        nsd = NsdDiscovery(context, identity.id) { onSeen(it) }
        started.value = true
        timer.scheduleWithFixedDelay({ runCatching { tick() } }, 1, 1, TimeUnit.SECONDS)
        updateAdvertising()
        refreshDevices()
    }

    // ---------- visibility and discovery ----------

    /** Called when the app comes to the screen or leaves it. */
    fun setForeground(fg: Boolean) {
        inForeground = fg
        if (!started.value) return
        if (fg) startBrowsing() else { stopBrowsing(); runCatching { trust.flush() } }
        updateAdvertising()
        TransferService.update(context, this)
    }

    fun setReceiving(on: Boolean) {
        _receiving.value = on
        prefs.edit().putBoolean("receiving", on).apply()
        updateAdvertising()
        TransferService.update(context, this)
    }

    /** Advertise on mDNS while someone could send to us: app open, ready to receive, or a transfer running. */
    private fun updateAdvertising() {
        val n = nsd ?: return
        val port = server?.port ?: return
        if (inForeground || _receiving.value || hasActiveTransfers()) n.register(identity.name, identity.id, identity.deviceType, identity.fingerprint, port)
        else n.unregister()
    }

    private fun startBrowsing() {
        if (browsing) return
        browsing = true
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("nearbynest-discovery").apply { setReferenceCounted(false); runCatching { acquire() } }
        nsd?.startBrowsing()
        val port = server?.port ?: Protocol.DEFAULT_TCP_PORT
        try {
            udp = UdpDiscovery(Beacon(id = identity.id, name = identity.name, t = identity.deviceType, port = port, fp = identity.fingerprint.take(16)), { onSeen(it) }).also { it.start() }
        } catch (e: Exception) {
            udp = null
        }
    }

    private fun stopBrowsing() {
        if (!browsing) return
        browsing = false
        udp?.close(); udp = null
        nsd?.stopBrowsing()
        nsd?.forget()
        runCatching { multicastLock?.release() }
        multicastLock = null
    }

    /** Restart discovery, for the refresh button. */
    fun rescan() {
        if (!inForeground) return
        stopBrowsing()
        startBrowsing()
    }

    private fun onSeen(d: NearbyDevice) {
        if (table.seen(d)) refreshDevices()
    }

    private var tickCount = 0
    private fun tick() {
        if (browsing && tickCount++ % 3 == 0) nsd?.refresh()
        if (table.expire()) refreshDevices()
        else if (tickCount % 30 == 0) devices.value.filter { it.paired && it.online }.map { it.id }.takeIf { it.isNotEmpty() }?.let { trust.touch(it) }
        banner.value = networkProblem()
    }

    fun refreshDevices() {
        if (!started.value) return
        val seen = table.list().associateBy { it.id }
        val trusted = trust.all().associateBy { it.id }
        seen.keys.filter { it in trusted }.takeIf { it.isNotEmpty() }?.let { trust.touch(it) }
        devices.value = (seen.keys + trusted.keys).map { DeviceUi(it, seen[it], trusted[it]) }
            .sortedWith(compareBy<DeviceUi>({ if (it.paired && it.online) 0 else if (it.online) 1 else 2 }, { it.name.lowercase() }))
    }

    private fun networkProblem(): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val lan = caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        if (lan) return null
        if (hotspotOn()) return null
        return "Wi-Fi is off or not connected. Join the same Wi-Fi as the other device (or turn on this phone's hotspot and connect the other device to it)."
    }

    private fun hotspotOn(): Boolean = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().any { ni ->
            ni.isUp && !ni.isLoopback && (ni.name.startsWith("ap") || ni.name.startsWith("swlan") || ni.name.startsWith("wlan")) &&
                ni.inetAddresses.toList().any { it is java.net.Inet4Address }
        }
    }.getOrDefault(false)

    fun say(text: String, error: Boolean = false) {
        notice.value = Notice(text, error)
        if (!inForeground) Notifications.info(context, if (error) "Nearby Nest: problem" else "Nearby Nest", text)
    }

    fun rename(name: String) {
        val n = name.trim().take(40)
        if (n.isEmpty() || n == identity.name) return
        AndroidIdentity.saveName(context, identity, n)
        this.name.value = n
        nsd?.unregister()
        updateAdvertising()
        if (browsing) { stopBrowsing(); startBrowsing() }
    }

    // ---------- pairing (this device asks) ----------

    fun pair(device: DeviceUi) {
        val seen = device.seen ?: return say(Errors.unreachable(device.name), true)
        if (device.id in busyDevices.value) return
        busyDevices.update { it + device.id }
        io.execute {
            try {
                val d = client.pair(seen.host, seen.port) {
                    val req = PinRequest(device.name)
                    pinRequest.value = req
                    try { req.answer.get(3, TimeUnit.MINUTES) } catch (e: Exception) { null } finally { pinRequest.compareAndSet(req, null) }
                }
                say("Paired with ${d.name}. You can send files now.")
            } catch (e: PairingException) {
                if (e.reason != PairingException.CANCELLED) say(Errors.describe(e, device.name), true)
            } catch (e: Exception) {
                say(Errors.describe(e, device.name), true)
            } finally {
                busyDevices.update { it - device.id }
                refreshDevices()
            }
        }
    }

    fun unpair(device: DeviceUi) {
        val seen = device.seen
        io.execute {
            client.unpair(device.id, seen?.host, seen?.port)
            refreshDevices()
            say("Unpaired ${device.name}.")
        }
    }

    /** Removes every paired device that isn't on the network right now. They can't be told, so they keep their side until they try to send. */
    fun removeOffline(): Int {
        val online = devices.value.filter { it.online }.map { it.id }.toSet()
        val gone = trust.all().map { it.id }.filter { it !in online }
        if (gone.isEmpty()) return 0
        trust.removeAll(gone)
        refreshDevices()
        say(if (gone.size == 1) "Removed 1 offline device." else "Removed ${gone.size} offline devices.")
        return gone.size
    }

    fun setAutoAccept(id: String, on: Boolean) {
        trust.byId(id)?.let { trust.put(it.copy(autoAccept = on)) }
    }

    // ---------- pairing (another device asks) ----------

    override fun onPairingRequest(peer: Hello, pin: String): Boolean {
        pinShown.value = PinShown(peer.id, peer.name, pin, System.currentTimeMillis() + Protocol.PIN_TTL_MS)
        Notifications.pairing(context, peer.name, pin)
        return true
    }

    override fun onPaired(device: TrustedDevice) {
        if (pinShown.value?.peerId == device.id) pinShown.value = null
        Notifications.cancelPairing(context)
        refreshDevices()
        say("Paired with ${device.name}.")
    }

    override fun onPairingFailed(peer: Hello, reason: String) {
        val shown = pinShown.value
        if (shown?.peerId != peer.id) return
        if (reason == PairingException.WRONG_PIN) pinShown.value = shown.copy(wrongPin = true)
        else {
            pinShown.value = null
            Notifications.cancelPairing(context)
            say(Errors.pairing(reason, peer.name), true)
        }
    }

    fun dismissPin() { pinShown.value = null; Notifications.cancelPairing(context) }

    override fun onUnpairedByPeer(deviceId: String) = refreshDevices()

    // ---------- receiving ----------

    override fun onOffer(peer: TrustedDevice, offer: Offer): Boolean {
        if (offer.kind == Offer.KIND_TEXT) return true
        if (peer.autoAccept) return true
        val prompt = OfferPrompt(offer.transferId, peer.id, peer.name, offer.items.map { it.path }, offer.totalSize)
        offers.update { it + prompt }
        Notifications.offer(context, prompt)
        val ok = try { prompt.answer.get(2, TimeUnit.MINUTES) } catch (e: Exception) { false }
        offers.update { list -> list.filter { it !== prompt } }
        Notifications.cancelOffer(context, prompt.transferId)
        return ok
    }

    fun decideOffer(transferId: String, accept: Boolean, always: Boolean = false) {
        val p = offers.value.firstOrNull { it.transferId == transferId } ?: return
        if (accept && always) setAutoAccept(p.peerId, true)
        if (accept) TransferService.update(context, this, expectTransfer = true)
        p.answer.complete(accept)
    }

    override fun onText(peer: TrustedDevice, text: String) {
        val t = TextPrompt(textIds.incrementAndGet(), peer.name, text)
        texts.update { it + t }
        if (!inForeground) Notifications.text(context, t)
    }

    fun dismissText(id: Long) = texts.update { list -> list.filter { it.id != id } }

    private fun edit(id: String, f: (TransferUi) -> TransferUi) =
        transfers.update { list -> list.map { if (it.id == id) f(it) else it } }

    private val speeds = ConcurrentHashMap<String, Speedometer>()
    private val lastUi = ConcurrentHashMap<String, Long>()

    private fun progress(id: String, bytes: Long, force: Boolean = false) {
        val now = System.nanoTime()
        val sp = speeds.getOrPut(id) { Speedometer() }
        val speed = sp.sample(bytes, now)
        if (!force && now - (lastUi[id] ?: 0) < 200_000_000L) return
        lastUi[id] = now
        edit(id) { it.copy(doneBytes = bytes, speed = speed, state = if (it.state == TransferState.Waiting) TransferState.Transferring else it.state) }
        TransferService.refresh(context, this)
    }

    override fun onStarted(peer: TrustedDevice, offer: Offer, alreadyVerifiedBytes: Long) {
        val existing = transfers.value.any { it.id == offer.transferId }
        if (existing) edit(offer.transferId) { it.copy(state = TransferState.Transferring, error = null, doneBytes = alreadyVerifiedBytes) }
        else transfers.update {
            listOf(TransferUi(offer.transferId, false, peer.id, peer.name, offer.items.map { FileUi(it.index, it.path, it.size) },
                state = TransferState.Transferring, doneBytes = alreadyVerifiedBytes)) + it
        }
        speeds[offer.transferId] = Speedometer().also { it.sample(alreadyVerifiedBytes, System.nanoTime()) }
        TransferService.update(context, this)
    }

    override fun onProgress(transferId: String, verifiedBytes: Long, totalBytes: Long) = progress(transferId, verifiedBytes)

    override fun onFileReceived(transferId: String, index: Int, location: String, fileHash: String) =
        edit(transferId) { t -> t.copy(files = t.files.map { if (it.index == index) it.copy(done = true, location = location) else it }) }

    override fun onComplete(transferId: String) {
        edit(transferId) { it.copy(state = TransferState.Complete, doneBytes = it.totalBytes, speed = 0.0) }
        finished(transferId)
        transfers.value.firstOrNull { it.id == transferId }?.let {
            Notifications.done(context, "Received from ${it.peerName}", "${it.title}. Every file was checked and is an exact copy.")
        }
    }

    override fun onFailed(transferId: String, reason: String, resumable: Boolean) {
        val cancelled = reason == "cancelled"
        val text = if (cancelled) null else Errors.receiveFailure(reason)
        edit(transferId) { it.copy(state = if (cancelled) TransferState.Cancelled else if (resumable) TransferState.Paused else TransferState.Failed, error = text, speed = 0.0) }
        finished(transferId)
        val t = transfers.value.firstOrNull { it.id == transferId }
        if (text != null && t != null) say("Receiving from ${t.peerName} stopped: $text", true)
    }

    // ---------- sending ----------

    fun sendUris(device: DeviceUi, uris: List<Uri>) = send(device) { SendItems.fromUris(context, uris) }
    fun sendTree(device: DeviceUi, tree: Uri) = send(device) { SendItems.fromTree(context, tree) }

    private fun send(device: DeviceUi, collect: () -> SendItems.Result) {
        if (!canSendTo(device)) return
        val seen = device.seen!!
        io.execute {
            val result = try { collect() } catch (e: Exception) { return@execute say(Errors.describe(e, device.name), true) }
            val items = result.items
            if (items.isEmpty()) return@execute say(if (result.skipped > 0) "Those files couldn't be opened. Pick them again." else "Nothing to send: the folder is empty.", true)
            if (items.size > Protocol.MAX_ITEMS) return@execute say("That's ${items.size} files; the limit is ${Protocol.MAX_ITEMS} per transfer.", true)
            if (result.skipped > 0) say("${Format.count(result.skipped, "file")} couldn't be read and will be skipped.", true)
            val listener = Listener()
            val session = client.newSend(seen.host, seen.port, device.id, items, listener)
            listener.id = session.transferId
            sessions[session.transferId] = session
            sendItems[session.transferId] = items
            transfers.update {
                listOf(TransferUi(session.transferId, true, device.id, device.name, session.offer.items.map { FileUi(it.index, it.path, it.size) })) + it
            }
            TransferService.update(context, this, expectTransfer = true)
            session.run()
        }
    }

    fun resume(t: TransferUi) {
        val d = devices.value.firstOrNull { it.id == t.peerId } ?: return say(Errors.unreachable(t.peerName), true)
        val items = sendItems[t.id] ?: return say("This transfer can't be resumed any more. Send the files again.", true)
        if (!canSendTo(d)) return
        val seen = d.seen!!
        val listener = Listener().also { it.id = t.id }
        val session = client.newSend(seen.host, seen.port, d.id, items, listener, t.id)
        sessions[t.id] = session
        edit(t.id) { it.copy(state = TransferState.Waiting, error = null) }
        TransferService.update(context, this, expectTransfer = true)
        io.execute { session.run(resume = true) }
    }

    fun cancel(t: TransferUi) {
        offers.value.firstOrNull { it.transferId == t.id }?.answer?.complete(false)
        if (t.outgoing) sessions[t.id]?.let { s -> io.execute { s.cancel() } }
        else server?.session(t.id)?.let { s -> io.execute { s.cancel() } }
        if (t.state == TransferState.Paused) { edit(t.id) { it.copy(state = TransferState.Cancelled) }; finished(t.id) }
    }

    fun sendText(device: DeviceUi, text: String) {
        if (!canSendTo(device) || text.isEmpty()) return
        if (text.toByteArray().size > Protocol.MAX_TEXT_BYTES) return say("That text is too long (64 KB max). Save it to a file and send the file.", true)
        val seen = device.seen!!
        io.execute {
            try {
                val declined = client.sendText(seen.host, seen.port, device.id, text)
                if (declined == null) say("Text sent to ${device.name}.") else say(Errors.decline(declined, device.name), true)
            } catch (e: Exception) {
                say(Errors.describe(e, device.name), true)
            }
        }
    }

    private fun canSendTo(d: DeviceUi): Boolean {
        when {
            !d.paired -> say("Pair with ${d.name} first.", true)
            d.identityChanged -> say(Errors.describe(ProtocolException(ErrorCodes.IDENTITY_CHANGED, ""), d.name), true)
            !d.online -> say(Errors.unreachable(d.name), true)
            else -> return true
        }
        return false
    }

    private inner class Listener : SendListener {
        lateinit var id: String
        private val peer get() = transfers.value.firstOrNull { it.id == id }?.peerName ?: "The other device"

        override fun onWaitingForAccept() = edit(id) { it.copy(state = TransferState.Waiting) }
        override fun onAccepted(alreadyDeliveredBytes: Long) {
            speeds[id] = Speedometer().also { it.sample(alreadyDeliveredBytes, System.nanoTime()) }
            edit(id) { it.copy(state = TransferState.Transferring, doneBytes = alreadyDeliveredBytes) }
            TransferService.update(context, this@Nest)
        }
        override fun onProgress(sentBytes: Long, totalBytes: Long) = progress(id, sentBytes)
        override fun onFileDelivered(index: Int, fileHash: String) =
            edit(id) { t -> t.copy(files = t.files.map { if (it.index == index) it.copy(done = true) else it }) }
        override fun onComplete() {
            edit(id) { it.copy(state = TransferState.Complete, doneBytes = it.totalBytes, speed = 0.0) }
            sessions.remove(id); sendItems.remove(id)
            finished(id)
            transfers.value.firstOrNull { it.id == id }?.let {
                Notifications.done(context, "Sent to ${it.peerName}", "${it.title}. ${it.peerName} confirmed every file is an exact copy.")
            }
        }
        override fun onDeclined(reason: String) {
            edit(id) { it.copy(state = TransferState.Declined, error = Errors.decline(reason, peer), speed = 0.0) }
            sessions.remove(id); sendItems.remove(id)
            finished(id)
            if (reason != Decline.USER) say(Errors.decline(reason, peer), true)
        }
        override fun onFailed(reason: String, resumable: Boolean) {
            if (reason == "cancelled") {
                edit(id) { it.copy(state = TransferState.Cancelled, speed = 0.0) }
                sessions.remove(id); sendItems.remove(id)
            } else {
                val text = if (reason.startsWith("connection lost") || reason.contains("timed out")) "the connection dropped" else reason
                edit(id) { it.copy(state = if (resumable) TransferState.Paused else TransferState.Failed, error = text, speed = 0.0) }
                if (!resumable) { sessions.remove(id); sendItems.remove(id) }
                say("Sending to $peer stopped: $text" + if (resumable) ". Tap Resume when it's back." else "", true)
            }
            finished(id)
        }
    }

    // ---------- history and service ----------

    fun hasActiveTransfers() = transfers.value.any { it.active }

    private fun finished(id: String) {
        speeds.remove(id); lastUi.remove(id)
        saveHistory()
        TransferService.update(context, this)
        updateAdvertising()
    }

    fun clearHistory() {
        transfers.update { list -> list.filter { it.active || it.state == TransferState.Paused } }
        saveHistory()
    }

    private val historyFile get() = File(context.filesDir, "history.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun saveHistory() = runCatching {
        val list = transfers.value.filter { !it.active }.take(200)
        val tmp = File(historyFile.path + ".tmp")
        tmp.writeText(json.encodeToString(ListSerializer(TransferUi.serializer()), list))
        tmp.renameTo(historyFile)
    }

    private fun loadHistory(): List<TransferUi> = runCatching {
        json.decodeFromString(ListSerializer(TransferUi.serializer()), historyFile.readText()).map {
            // Transfers that were open when the app stopped can't be resumed from here.
            if (it.state == TransferState.Paused || it.active) it.copy(state = TransferState.Failed, error = "the app was closed", speed = 0.0) else it
        }
    }.getOrDefault(emptyList())

    /** Smoothed bytes per second. */
    private class Speedometer {
        private var lastBytes = -1L
        private var lastTime = 0L
        private var speed = 0.0
        @Synchronized fun sample(bytes: Long, now: Long): Double {
            if (lastBytes < 0) { lastBytes = bytes; lastTime = now; return 0.0 }
            val dt = (now - lastTime) / 1e9
            if (dt >= 0.25) {
                val inst = (bytes - lastBytes).coerceAtLeast(0) / dt
                speed = if (speed == 0.0) inst else speed * 0.7 + inst * 0.3
                lastBytes = bytes; lastTime = now
            }
            return speed
        }
    }
}
