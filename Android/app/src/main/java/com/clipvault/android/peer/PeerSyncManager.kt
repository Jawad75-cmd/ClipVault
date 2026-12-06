package com.clipvault.android.peer

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.clipvault.android.util.ClipVaultEvents
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.clipvault.android.data.ClipStore
import com.clipvault.android.data.PeerClip
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.KeyStore
import java.security.SecureRandom
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** LAN peer sync using the ClipVault TCP/AES-GCM protocol and additive Mesh V1 manifests. */
class PeerSyncManager private constructor(private val app: Context, private val listenPort: Int = PORT, private val isolatedTest: Boolean = false) {
    companion object {
        const val PORT = 49731
        private const val MAX_FRAME = 4 * 1024 * 1024
        private const val CHUNK = 48 * 1024
        private const val MAX_BINARY = 5L * 1024 * 1024 * 1024
        fun notifyLocalChange() {
            singleton?.scheduleSyncSoon()
        }
        @Volatile private var singleton: PeerSyncManager? = null
        fun get(context: Context): PeerSyncManager = singleton ?: synchronized(this) {
            singleton ?: PeerSyncManager(context.applicationContext).also { singleton = it }
        }
        fun openForTests(context: Context, port: Int = 49921): PeerSyncManager {
            check(context.packageName == "com.clipvault.android.batchonetest") { "Isolated test package required" }
            return PeerSyncManager(context.applicationContext, port, true)
        }
        fun parseLink(raw: String): Pairing? {
            return try {
                val uri = URI(raw.trim())
                if (uri.scheme != "clipvault" || uri.host != "pair") return null
                val entries = uri.rawQuery?.split('&')?.mapNotNull {
                    val parts = it.split('=', limit=2)
                    if (parts.size == 2) java.net.URLDecoder.decode(parts[0], "UTF-8") to
                        java.net.URLDecoder.decode(parts[1], "UTF-8") else null
                } ?: return null
                val query = entries.toMap()
                if (query.size != entries.size) return null
                val host = query["host"] ?: return null
                if (!host.matches(Regex("[0-9.]{7,15}"))) return null
                val ip = java.net.InetAddress.getByName(host)
                if (ip !is Inet4Address || host != ip.hostAddress || !privateAddress(ip)) return null
                val port = query["port"]?.toIntOrNull() ?: return null
                if (port !in 1024..65535) return null
                val encoded = query["key"] ?: return null
                val secret = Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
                if (secret.size != 32) return null
                Pairing(ip.hostAddress ?: host, port, secret,
                    query["device"]?.takeIf(::validId) ?: meshFingerprint(secret))
            } catch (_: Exception) { null }
        }
        private fun validId(id: String) = id.matches(Regex("[0-9A-F]{64}"))
        private fun meshFingerprint(key: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(key).joinToString("") { "%02X".format(it) }

        private fun privateAddress(ip: Inet4Address): Boolean {
            val b = ip.address.map { it.toInt() and 0xff }
            return b[0] == 127 || b[0] == 10 || (b[0] == 192 && b[1] == 168) ||
                (b[0] == 172 && b[1] in 16..31)
        }
    }
    data class Pairing(val host: String, val port: Int, val key: ByteArray, val id: String)
    data class SyncResult(val success: Boolean, val sent: Int, val received: Int, val error: String? = null, val deferred: Boolean = false, val failures: List<SyncFailure> = emptyList())
    data class SyncFailure(val device: String, val reason: String)

    private val settings = PeerSecretSettings(app)
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val outgoing = AtomicBoolean(false)
    private val peers = CopyOnWriteArrayList<String>()
    private var hostKey: ByteArray
    private var server: ServerSocket? = null
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            scheduleSyncSoon()
            sendRemovalNotices()
        }
    }
    private val sessions = mutableMapOf<Socket, Long>()
    private val connectedPeers = mutableMapOf<Socket, String>()
    private val deviceTypes = mutableMapOf<String, String>()
    private val removalNotices = linkedMapOf<String, String>()
    private data class PairwiseDeparture(val id: String, val link: String, val sender: String, val senderKey: String,
        val createdAt: String = "", val replacementKey: String = "")
    private val pairwiseDepartures = mutableListOf<PairwiseDeparture>()
    private val departedPeers = mutableMapOf<String, String>()
    private val explicitPairings = mutableMapOf<String, Instant>()
    private val sessionPeers = mutableMapOf<Socket, String>()
    private data class Departure(val link: String, val device: String, val retiredKey: String)
    private val departures = linkedSetOf<Departure>()
    private val sendingNotices = AtomicBoolean(false)
    private val noticeRetry = Runnable { sendRemovalNotices() }
    private val scopeFields = mapOf("Text" to "TextConsent", "Image" to "ImageEnabled", "File" to "FileEnabled")
    @Volatile private var syncing = false
    @Volatile private var deviceSnapshot: List<TrustedDevice> = emptyList()
    @Volatile private var enabledKinds: Set<String> = setOf("Image", "File")
    fun isSyncing() = syncing
    private fun syncActivity() = synchronized(lock) {
        syncing = outgoing.get() || sessions.isNotEmpty()
        ClipVaultEvents.syncActivity(syncing)
    }
    private val revoked = linkedSetOf<String>()
    private val retired = linkedSetOf<String>()
    private val legacyBlocked = mutableSetOf<String>()
    private val endpointTimes = mutableMapOf<String, Instant>()
    private val introduced = mutableSetOf<String>()
    private val names = mutableMapOf<String, String>()
    private var deviceId: String
    private var membershipRevoked = false
    private var generation = 0L
    private var listener: Thread? = null
    private val random = SecureRandom()
    private fun publishProgress(peer: TransferPeer, direction: String, item: PeerClip, moved: Long, total: Long, since: Long) {
        ClipVaultEvents.progress(ClipVaultEvents.Transfer(direction, item.kind, moved, total,
            (System.nanoTime() - since) / 1_000_000, item.content.take(180), peer.label,
            "$direction:${item.id}:$since"))
    }

    private val signalHandler = Handler(Looper.getMainLooper())
    private val debouncedSync = Runnable {
        if (running.get() && peers.isNotEmpty())
            Thread({ syncAll() }, "ClipVaultP2PChanges").start()
    }
    private val retryLinks = linkedSetOf<String>()
    private val retryPending = Runnable {
        if (running.get()) Thread({ syncPendingRetries() }, "ClipVaultPeerRetry").start()
    }

    /** Push local mutations quickly; batch bursts of copy/delete/reorder into one session. */
    fun scheduleSyncSoon() {
        if (isolatedTest) return
        if (!running.get() || peers.isEmpty()) return
        signalHandler.removeCallbacks(debouncedSync)
        signalHandler.postDelayed(debouncedSync, 600L)
    }
    @Volatile var lastResult: SyncResult? = null
        private set
    var onResult: ((SyncResult) -> Unit)? = null
    @Volatile var lastError: String? = null
        private set
    private val receivePauses = TransferPausePolicy(File(app.filesDir, "receive-pauses.dat"))
    init {
        PeerStagingFiles.cleanupAtProcessStart(app.cacheDir)
        ClipVaultEvents.initializeHistory(app)
        val loaded = settings.load()
        updateScopeSnapshot(loaded)
        val encoded = loaded.optString("HostKey", "")
        val existing = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: Exception) { byteArrayOf() }
        hostKey = if (existing.size == 32) existing else ByteArray(32).also { random.nextBytes(it) }
        deviceId = loaded.optString("DeviceId").takeIf(::validId) ?: newIdentity()
        membershipRevoked = loaded.optBoolean("MembershipRevoked")
        val legacy = loaded.optJSONArray("BlockedPeers") ?: JSONArray()
        for (i in 0 until legacy.length()) legacyBlocked.add(legacy.optString(i))
        revoked.addAll(readIds(loaded, "MeshRevoked"))
        retired.addAll(readIds(loaded, "MeshRetired"))
        introduced.addAll(readIds(loaded, "Introduced"))
        val timestamps = loaded.optJSONObject("EndpointTimes") ?: JSONObject()
        timestamps.keys().forEach { endpointTimes[it] = parseTime(timestamps.optString(it)) }
        val savedNames = loaded.optJSONObject("PeerNames") ?: JSONObject()
        savedNames.keys().forEach { names[it] = savedNames.optString(it) }
        val types = loaded.optJSONObject("DeviceTypes") ?: JSONObject()
        types.keys().forEach { deviceTypes[it] = types.optString(it) }
        val pending = loaded.optJSONObject("RemovalNotices") ?: JSONObject()
        pending.keys().forEach { id ->
            val link = pending.optString(id)
            if (id in revoked && parseLink(link)?.id == id) removalNotices[id] = link
        }
        val savedDepartures = loaded.optJSONArray("Departures") ?: JSONArray()
        for (i in 0 until savedDepartures.length()) {
            val record = savedDepartures.optJSONObject(i) ?: continue
            val link = record.optString("Link")
            val device = record.optString("Device")
            val key = record.optString("RetiredKey")
            if (validId(device) && validId(key) && parseLink(link) != null) departures.add(Departure(link, device, key))
        }
        val ended = loaded.optJSONObject("DepartedPeers") ?: JSONObject()
        ended.keys().forEach { id ->
            val key = ended.optString(id)
            if (validId(id) && validId(key)) departedPeers[id] = key
        }
        val pairingTimes = loaded.optJSONObject("ExplicitPairings") ?: JSONObject()
        pairingTimes.keys().forEach { id ->
            if (validId(id)) explicitPairings[id] = parseTime(pairingTimes.optString(id))
        }
        val queued = loaded.optJSONArray("PairwiseDepartures") ?: JSONArray()
        for (index in 0 until queued.length()) {
            val notice = queued.optJSONObject(index) ?: continue
            val id = notice.optString("Id")
            val link = notice.optString("Link")
            val sender = notice.optString("Sender")
            val senderKey = notice.optString("SenderKey")
            if (id.isNotBlank() && parseLink(link) != null && validId(sender) && validId(senderKey))
                pairwiseDepartures.add(PairwiseDeparture(id, link, sender, senderKey,
                    notice.optString("DepartureAt"), notice.optString("ReplacementKey")))
        }
        val links = loaded.optJSONArray("Connections") ?: JSONArray()
        for (i in 0 until links.length()) {
            val link = links.optString(i)
            val peer = parseLink(link) ?: continue
            if (allowed(peer) && peers.size < 127 && peers.none { parseLink(it)?.id == peer.id }) {
                peers.add(link)
                names[fingerprint(peer.key)]?.let { names.putIfAbsent(peer.id, it) }
            }
        }
        save()
    }

    private fun save() {
        synchronized(lock) {
            val old = settings.load()
            old.put("HostKey", Base64.encodeToString(hostKey, Base64.NO_WRAP))
            old.put("Connections", JSONArray(peers.toList()))
            old.put("DeviceId", deviceId)
            old.put("DeviceTypes", JSONObject(deviceTypes))
            old.put("RemovalNotices", JSONObject(removalNotices))
            old.put("DepartedPeers", JSONObject(departedPeers))
            old.put("ExplicitPairings", JSONObject(explicitPairings.mapValues { it.value.toString() }))
            old.put("PairwiseDepartures", JSONArray(pairwiseDepartures.map {
                JSONObject().put("Id", it.id).put("Link", it.link)
                    .put("Sender", it.sender).put("SenderKey", it.senderKey)
                    .put("DepartureAt", it.createdAt).put("ReplacementKey", it.replacementKey)
            }))
            old.put("Departures", JSONArray(departures.map {
                JSONObject().put("Link", it.link).put("Device", it.device).put("RetiredKey", it.retiredKey)
            }))
            old.put("MembershipRevoked", membershipRevoked)
            old.put("MeshRevoked", JSONArray(revoked.toList()))
            old.put("MeshRetired", JSONArray(retired.toList()))
            old.put("Introduced", JSONArray(introduced.toList()))
            old.put("EndpointTimes", JSONObject(endpointTimes.mapValues { it.value.toString() }))
            old.put("PeerNames", JSONObject(names))
            settings.save(old)
            updateDeviceSnapshot()
        }
    }
    fun isRunning() = running.get()
    fun pairedCount() = peers.size
    /** Never expose pairing links or secret keys to the management UI. */
    fun pairedDevices(): List<TrustedDevice> = deviceSnapshot

    private fun updateDeviceSnapshot() {
        val connectedIds = connectedPeers.values.toSet()
        deviceSnapshot = peers.mapNotNull { link -> parseLink(link)?.let { peer ->
            val name = names[peer.id] ?: "Device ${peer.id.take(6)}"
            TrustedDevice(peer.id, if (peer.id in introduced) "$name · Mesh" else name,
                deviceTypes[peer.id], peer.id in connectedIds)
        } }
    }
    data class TrustedDevice(val id: String, val label: String, val type: String?, val connected: Boolean)

    private fun trackConnected(socket: Socket, id: String, remote: JSONObject) {
        synchronized(lock) {
            if (socket.isClosed || socket !in sessions) return
            connectedPeers[socket] = id
            val type = remote.optString("DeviceType")
            if (type in setOf("phone", "tablet", "laptop", "desktop") && deviceTypes.put(id, type) != type) save()
            else updateDeviceSnapshot()
        }
        ClipVaultEvents.changed("device_connection")
    }

    private fun endSession(socket: Socket) {
        val changed = synchronized(lock) {
            sessionPeers.remove(socket)
        sessions.remove(socket)
            (connectedPeers.remove(socket) != null).also { if (it) updateDeviceSnapshot() }
        }
        syncActivity()
        if (changed) ClipVaultEvents.changed("device_connection")
    }

    private fun ourDeviceName(): String = (Build.MANUFACTURER + " " + Build.MODEL).trim().take(60)
    private fun fingerprint(key: ByteArray): String = Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(key), Base64.NO_WRAP)
    private fun newKey() = ByteArray(32).also(random::nextBytes)
    private fun newIdentity() = newKey().joinToString("") { "%02X".format(it) }
    private fun allowed(peer: Pairing): Boolean {
        return peer.id != deviceId && !peer.key.contentEquals(hostKey) && peer.id !in revoked &&
            peer.id !in departedPeers &&
            meshFingerprint(peer.key) !in retired &&
            fingerprint(peer.key) !in legacyBlocked
    }
    private fun readIds(json: JSONObject, field: String): Set<String> {
        if (!json.has(field)) return emptySet()
        val values = json.getJSONArray(field)
        if (values.length() > 4096) throw IOException("Mesh history exceeds limit")
        return (0 until values.length()).map { values.getString(it) }.onEach {
            if (!validId(it)) throw IOException("Invalid mesh identity")
        }.toSet()
    }
    private fun rotate() {
        retired.add(meshFingerprint(hostKey))
        hostKey = newKey()
        generation++
    }
    private fun cancelSessions(except: Socket? = null) {
        sessions.filter { (socket, epoch) -> socket !== except && epoch != generation }
            .keys.forEach { runCatching { it.close() } }
    }
    fun removePairedDevice(id: String): Boolean = synchronized(lock) {
        val link = peers.firstOrNull { parseLink(it)?.id == id } ?: return@synchronized false
        val peer = parseLink(link) ?: return@synchronized false
        val replacement = newKey()
        pairwiseDepartures.add(PairwiseDeparture(java.util.UUID.randomUUID().toString(), link, deviceId,
            meshFingerprint(hostKey), Instant.now().toString(), meshFingerprint(replacement)))
        endPairing(peer.id, meshFingerprint(peer.key), replacement = replacement)
        membershipChanged()
        sendRemovalNotices()
        true
    }

    private fun endPairing(id: String, key: String, rotateKey: Boolean = true, replacement: ByteArray? = null) {
        peers.removeAll { parseLink(it)?.id == id }
        departedPeers[id] = key
        introduced.remove(id)
        endpointTimes.remove(id)
        names.remove(id)
        deviceTypes.remove(id)
        if (rotateKey) hostKey = replacement ?: newKey()
        save()
        sessionPeers.filterValues { it == id }.keys.toList().forEach { runCatching { it.close() } }
    }

    private fun acceptPairwiseDeparture(packet: JSONObject, output: DataOutputStream, key: ByteArray) {
        val notice = packet.optString("DepartureId")
        val sender = packet.optString("DepartureSender")
        val fingerprint = packet.optString("DepartureKey")
        if (runCatching { java.util.UUID.fromString(notice) }.isFailure || !validId(sender) || !validId(fingerprint)) return
        val replacement = packet.optString("DepartureReplacementKey")
        val createdAt = parseTime(packet.optString("DepartureAt"))
        val accepted = synchronized(lock) {
            if (departedPeers[sender]?.let { it == fingerprint || it == replacement } == true) true
            else {
                val peer = peers.mapNotNull(::parseLink).firstOrNull {
                    it.id == sender && (meshFingerprint(it.key) == fingerprint ||
                        (createdAt > (explicitPairings[sender] ?: Instant.EPOCH) && meshFingerprint(it.key) == replacement))
                }
                    ?: return@synchronized false
                endPairing(peer.id, meshFingerprint(peer.key), rotateKey = !packet.optBoolean("DepartureReset"))
                membershipChanged()
                true
            }
        }
        if (accepted) sendJson(output, key, JSONObject().put("Type", "departure-ack").put("DepartureId", notice))
    }

    fun allowsKind(kind: String): Boolean = (if (kind == "Folder") "File" else kind) in enabledKinds
    private fun updateScopeSnapshot(state: JSONObject) {
        enabledKinds = scopeFields.keys.filter { allowsKind(state, it) }.toSet()
    }
    private fun allowsKind(state: JSONObject, kind: String): Boolean {
        val normalized = if (kind == "Folder") "File" else kind
        val field = scopeFields[normalized] ?: return false
        return state.optBoolean(field, normalized != "Text")
    }

    fun setKindEnabled(kind: String, enabled: Boolean) {
        val field = scopeFields[kind] ?: return
        synchronized(lock) {
            val state = settings.load()
            val scope = state.optJSONObject("SyncScope") ?: JSONObject()
            if (scope.has(kind) && allowsKind(state, kind) == enabled) return
            val last = parseTime(scope.optJSONObject(kind)?.optString("UpdatedAtUtc").orEmpty())
            val stamp = maxOf(Instant.now(), last.plusNanos(1))
            scope.put(kind, JSONObject().put("Enabled", enabled)
                .put("UpdatedAtUtc", stamp.toString()).put("DeviceId", deviceId))
            settings.save(state.put(field, enabled).put("SyncScope", scope))
            updateScopeSnapshot(state)
        }
        membershipChanged()
    }

    private fun mergeScope(remote: JSONObject): Boolean {
        val incoming = remote.optJSONObject("SyncScope") ?: return false
        val state = settings.load()
        val local = state.optJSONObject("SyncScope") ?: JSONObject()
        val latest = Instant.now().plusSeconds(300)
        var changed = false
        for ((kind, field) in scopeFields) {
            val record = incoming.optJSONObject(kind) ?: continue
            val enabled = record.opt("Enabled") as? Boolean ?: continue
            val author = record.optString("DeviceId")
            if (!validId(author) || author in revoked) continue
            val time = parseTime(record.optString("UpdatedAtUtc"))
            if (time == Instant.EPOCH || time > latest) continue
            val previous = local.optJSONObject(kind)
            val previousTime = parseTime(previous?.optString("UpdatedAtUtc").orEmpty())
            if (time < previousTime || (time == previousTime && author <= previous?.optString("DeviceId").orEmpty())) continue
            local.put(kind, record)
            state.put(field, enabled)
            changed = true
        }
        if (changed) {
            settings.save(state.put("SyncScope", local))
            updateScopeSnapshot(state)
        }
        return changed
    }

    fun currentLink(): String = synchronized(lock) {
        check(!membershipRevoked) { "Pair again to rejoin the trusted group" }
        val ip = (if (isolatedTest) "127.0.0.1" else localIp()) ?: throw IOException("Connect to the same Wi-Fi network as your computer")
        val secret = Base64.encodeToString(hostKey, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        "clipvault://pair?host=$ip&port=$listenPort&key=$secret&device=$deviceId"
    }
    private fun localIp(): String? {
        val names = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        val interfaces = names.sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("eth")) 0 else 1 }
        return interfaces.asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<Inet4Address>().firstOrNull { privateAddress(it) }?.hostAddress
    }

    fun pair(link: String): SyncResult {
        val invitation = link.trim()
        val newPeer = parseLink(invitation) ?: throw IllegalArgumentException("Invalid ClipVault pairing link")
        var previousLink: String?
        var previousKey: String?
        var previousStamp: Instant?
        var wasIntroduced: Boolean
        synchronized(lock) {
            if (membershipRevoked) resetMembership()
            previousKey = departedPeers[newPeer.id]
            if (previousKey == meshFingerprint(newPeer.key)) throw IOException("This invitation has been revoked")
            previousLink = peers.firstOrNull { parseLink(it)?.id == newPeer.id }
            previousStamp = endpointTimes[newPeer.id]
            wasIntroduced = newPeer.id in introduced
            departedPeers.remove(newPeer.id)
            if (!allowed(newPeer) || !remember(invitation, "", Instant.EPOCH, discovered = false, manual = true)) {
                previousKey?.let { departedPeers[newPeer.id] = it }
                throw IOException("Cannot add trusted device")
            }
            save()
        }
        try {
            return syncOne(invitation, report = true, explicitPair = true).also {
                synchronized(lock) { recordExplicitPairing(newPeer.id) }
                membershipChanged()
            }
        } catch (error: Exception) {
            synchronized(lock) {
                if (peers.remove(invitation)) {
                    previousLink?.let { peers.add(it) }
                    previousKey?.let { departedPeers[newPeer.id] = it }
                    if (previousStamp == null) endpointTimes.remove(newPeer.id)
                    else endpointTimes[newPeer.id] = previousStamp!!
                    if (wasIntroduced) introduced.add(newPeer.id)
                    save()
                }
            }
            membershipChanged()
            throw error
        }
    }
    private fun recordExplicitPairing(id: String) {
        explicitPairings[id] = Instant.now()
        pairwiseDepartures.removeAll { parseLink(it.link)?.id == id }
        save()
    }

    private fun resetMembership() {
        explicitPairings.clear()
        generation++
        cancelSessions()
        peers.clear()
        removalNotices.clear()
        settings.save(settings.load().apply { remove("SyncScope") })
        endpointTimes.clear()
        introduced.clear()
        names.clear()
        deviceTypes.clear()
        revoked.clear()
        retired.clear()
        membershipRevoked = false
        deviceId = newIdentity()
        hostKey = newKey()
        save()
    }
    fun revokeAll() {
        synchronized(lock) {
            val fingerprint = meshFingerprint(hostKey)
            peers.forEach { departures.add(Departure(it, deviceId, fingerprint)) }
            resetMembership()
        }
        ClipVaultEvents.changed("paired")
        sendRemovalNotices()
    }
    private val inboundAdmission = PeerAdmission(8, 4)
    private fun inboundPool() = java.util.concurrent.ThreadPoolExecutor(0, 8, 30L,
        java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue<Runnable>(),
        java.util.concurrent.ThreadFactory { task -> Thread(task, "ClipVaultPeerIncoming").apply { isDaemon = true } })
    private var inboundWorkers = inboundPool()
    private fun deadlinePool() = java.util.concurrent.ScheduledThreadPoolExecutor(1,
        java.util.concurrent.ThreadFactory { task -> Thread(task, "ClipVaultHandshakeDeadline").apply { isDaemon = true } }).apply {
            removeOnCancelPolicy = true
        }
    private var handshakeDeadlines = deadlinePool()
    fun testConnectionCounts(): Pair<Int, Int> {
        check(isolatedTest)
        return inboundAdmission.counts()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val s = ServerSocket()
        try {
            s.reuseAddress = true
            s.bind(if (isolatedTest) InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), listenPort) else InetSocketAddress(listenPort), 8)
            server = s
        } catch (e: Exception) {
            running.set(false); lastError = "Cannot listen: ${e.message}"; throw e
        }
        if (inboundWorkers.isShutdown) inboundWorkers = inboundPool()
        if (handshakeDeadlines.isShutdown) handshakeDeadlines = deadlinePool()
        listener = Thread({
            while (running.get()) {
                try {
                    val socket = s.accept()
                    val ticket = inboundAdmission.acquire()
                    if (ticket == null) { socket.close(); continue }
                    val epoch = synchronized(lock) {
                        if (running.get()) { sessions[socket] = generation; generation } else -1L
                    }
                    if (epoch == -1L) { ticket.close(); socket.close(); continue }
                    var deadline: java.util.concurrent.ScheduledFuture<*>? = null
                    try {
                        socket.soTimeout = 5_000
                        deadline = handshakeDeadlines.schedule({ runCatching { socket.close() } }, 5, java.util.concurrent.TimeUnit.SECONDS)
                        val handshakeDeadline = deadline
                        inboundWorkers.execute {
                            socket.use {
                                try { incoming(it, ticket, epoch, handshakeDeadline) }
                                catch (e: Exception) { lastError = e.message; report(SyncResult(false, 0, 0, e.message)) }
                                finally { handshakeDeadline.cancel(false); ticket.close(); endSession(it) }
                            }
                        }
                    } catch (e: Exception) {
                        deadline?.cancel(false); runCatching { socket.close() }; ticket.close(); endSession(socket)
                        if (running.get() && e !is java.util.concurrent.RejectedExecutionException) lastError = e.message
                    }
                } catch (e: IOException) { if (running.get()) lastError = e.message }
            }
        }, "ClipVaultPeerListener").apply { isDaemon = true; start() }
        if (!isolatedTest) {
            connectivity.registerDefaultNetworkCallback(networkCallback)
            scheduleSyncSoon()
            sendRemovalNotices()
        }
    }
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        runCatching { server?.close() }
        synchronized(lock) { generation++; cancelSessions() }
        listener?.interrupt()
        inboundWorkers.shutdownNow()
        handshakeDeadlines.shutdownNow()
        signalHandler.removeCallbacks(debouncedSync)
        signalHandler.removeCallbacks(retryPending)
        signalHandler.removeCallbacks(noticeRetry)
        synchronized(lock) { retryLinks.clear() }
        server = null
    }
    fun syncAll(): SyncResult = syncLinks(peers.toList(), retry = false)

    fun retryTransfers(): SyncResult {
        receivePauses.clear()
        synchronized(transferLock) { pausedTransfers.clear() }
        return syncAll()
    }

    private fun syncPendingRetries() {
        val pending = synchronized(lock) { retryLinks.filter { it in peers } }
        if (pending.isNotEmpty()) syncLinks(pending, retry = true)
    }

    private fun syncLinks(links: List<String>, retry: Boolean): SyncResult {
        if (!outgoing.compareAndSet(false, true)) {
            if (retry) signalHandler.postDelayed(retryPending, 35_000L)
            else scheduleSyncSoon()
            return SyncResult(true, 0, 0, deferred = true)
        }
        syncActivity()
        try {
            if (links.isEmpty()) return SyncResult(true, 0, 0)
            var sent = 0; var received = 0; var failures = 0
            var lastFailure: String? = null
            val deviceFailures = mutableListOf<SyncFailure>()
            for (link in links) {
                try {
                    val result = syncOne(link, report = false)
                    sent += result.sent; received += result.received
                    synchronized(lock) { retryLinks.remove(link) }
                } catch (e: Exception) {
                    failures++; lastFailure = e.message
                    val failedPeer = parseLink(link)
                    val device = failedPeer?.let { synchronized(lock) { names[it.id] } }?.takeIf { it.isNotBlank() }
                        ?: failedPeer?.let { "Device " + it.id.take(6) } ?: "Unknown device"
                    deviceFailures.add(SyncFailure(device, e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName))
                    synchronized(lock) { if (running.get() && link in peers) retryLinks.add(link) }
                }
            }
            return SyncResult(failures == 0, sent, received, lastFailure, failures = deviceFailures).also { report(it) }
        } finally {
            outgoing.set(false)
            syncActivity()
            synchronized(lock) {
                retryLinks.retainAll(peers.toSet())
                signalHandler.removeCallbacks(retryPending)
                if (running.get() && retryLinks.isNotEmpty()) signalHandler.postDelayed(retryPending, 35_000L)
            }
        }
    }
    private fun syncOne(link: String, report: Boolean, explicitPair: Boolean = false): SyncResult {
        val peer = parseLink(link) ?: throw IOException("Saved pairing link is invalid")
        val result = Socket().use { socket ->
            val epoch = synchronized(lock) {
                check(!membershipRevoked && allowed(peer)) { "Device invitation is no longer trusted" }
                sessions[socket] = generation
                sessionPeers[socket] = peer.id
                syncActivity()
                generation
            }
            try {
                socket.connect(InetSocketAddress(peer.host, peer.port), 12_000)
                socket.soTimeout = 10_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                beginWire(input, output, peer.key, true)
                val own = snapshot()
                sendJson(output, peer.key, manifest(own).put("ExplicitPair", explicitPair))
                val remote = readJson(input, peer.key)
                checkManifest(remote)
                val transfer = TransferPeer(peer.id, peerLabel(peer.id, peer.host), socket, controls = remote.optBoolean("TransferControlV1"), appliedAck = remote.optBoolean("ItemAppliedAckV1"))
                socket.soTimeout = 3 * 60 * 60 * 1000
                if (explicitPair && remote.has("PairingAccepted") && !remote.optBoolean("PairingAccepted"))
                    throw IOException(remote.optString("PairingError", "The other device did not accept pairing"))
                synchronized(lock) {
                    check(generation == epoch) { "Trusted devices changed" }
                    mergeManifest(remote, peer)
                    if (generation != epoch || membershipRevoked) {
                        cancelSessions()
                        return SyncResult(true, 0, 0)
                    }
                }
                trackConnected(socket, peer.id, remote)
                val sent = sendNewer(input, output, peer.key, own, remote, transfer)
                sendJson(output, peer.key, JSONObject().put("Type", "done"))
                SyncResult(true, sent, receiveItems(input, output, peer.key, transfer))
            } finally {
                endSession(socket)
            }
        }
        if (report) report(result)
        return result
    }
    private fun incoming(socket: Socket, ticket: PeerAdmission.Ticket, epoch: Long,
        handshakeDeadline: java.util.concurrent.ScheduledFuture<*>) {
        val key = synchronized(lock) {
            check(running.get() && generation == epoch && sessions[socket] == epoch) { "Device authorization changed" }
            syncActivity()
            hostKey.copyOf()
        }
        try {
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            beginWire(input, output, key, false)
            val remote = readJson(input, key)
            if (remote.optString("Type") == "transfer-cancel") {
                acceptTransferCancel(remote, output, key)
                return
            }
            if (remote.optString("Type") == "departure") {
                acceptPairwiseDeparture(remote, output, key)
                return
            }
            checkManifest(remote)
            val address = socket.inetAddress.hostAddress.orEmpty()
            val returnPeer = parseLink(remote.optString("ReturnLink"))
            val peerId = returnPeer?.id ?: synchronized(lock) {
                peers.mapNotNull(::parseLink).filter { it.host == address }.singleOrNull()?.id
            } ?: "incoming:$address"
            val transfer = TransferPeer(peerId, peerLabel(peerId, address, remote.optString("DeviceName")), socket,
                controls = remote.optBoolean("TransferControlV1"), appliedAck = remote.optBoolean("ItemAppliedAckV1"))
            val own = snapshot()
            var newlyPaired = false
            val response = synchronized(lock) {
                val known = returnPeer == null || peers.any { link ->
                    parseLink(link)?.let { it.id == returnPeer.id || it.key.contentEquals(returnPeer.key) } == true
                }
                check(generation == epoch) { "Trusted devices changed" }
                if (returnPeer != null) {
                    val former = departedPeers[returnPeer.id]
                    if (former != null && remote.optBoolean("ExplicitPair") && former != meshFingerprint(returnPeer.key))
                        departedPeers.remove(returnPeer.id)
                    if (!allowed(returnPeer)) throw IOException("Device has been removed")
                    sessionPeers[socket] = returnPeer.id
                }
                if (remote.has("MeshDeparture")) {
                    val departed = remote.optString("MeshDeparture")
                    if (remote.optInt("MeshVersion") != 1 || !validId(departed) || departed == deviceId ||
                        departed !in readIds(remote, "MeshRevoked") || returnPeer != null)
                        throw IOException("Invalid departure notice")
                }
                val removalOnly = remote.optBoolean("RemovalNotice")
                if (removalOnly && (remote.optInt("MeshVersion") != 1 || deviceId !in readIds(remote, "MeshRevoked")))
                    throw IOException("Invalid removal notice")
                if (!membershipRevoked) mergeManifest(remote, returnPeer)
                if (membershipRevoked) {
                    cancelSessions(socket)
                    if (!removalOnly) return
                    JSONObject().put("Type", "removed")
                } else {
                    newlyPaired = !known && peers.any { parseLink(it)?.id == returnPeer?.id }
                    if (returnPeer != null && remote.optBoolean("ExplicitPair") &&
                        peers.any { parseLink(it)?.id == returnPeer.id }) recordExplicitPairing(returnPeer.id)
                    manifest(own.filter { allowsKind(it.kind) })
                }
            }
            ticket.authenticated()
            handshakeDeadline.cancel(false)
            socket.soTimeout = 3 * 60 * 60 * 1000
            try {
                sendJson(output, key, response)
                if (newlyPaired) {
                    ClipVaultEvents.changed("device_paired")
                    membershipChanged()
                }
            } finally {
                synchronized(lock) {
                    if (generation != epoch) cancelSessions(socket)
                }
            }
            if (remote.has("MeshDeparture") || synchronized(lock) { generation != epoch }) return
            if (returnPeer != null) trackConnected(socket, returnPeer.id, remote)
            val received = receiveItems(input, output, key, transfer)
            val sent = sendNewer(input, output, key, own, remote, transfer)
            sendJson(output, key, JSONObject().put("Type", "done"))
            report(SyncResult(true, sent, received))
        } finally {
            endSession(socket)
        }
    }
    private fun sendRemovalNotices() {
        if (!sendingNotices.compareAndSet(false, true)) return
        Thread({
            try {
                sendPairwiseDepartures()
                sendDepartures()
                val pending = synchronized(lock) { removalNotices.toMap() }
                for ((id, link) in pending) {
                    val peer = parseLink(link) ?: continue
                    val notice = synchronized(lock) {
                        if (membershipRevoked || removalNotices[id] != link) null
                        else manifest(emptyList()).put("RemovalNotice", true)
                    } ?: continue
                    val acknowledged = runCatching {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(peer.host, peer.port), 4_000)
                            socket.soTimeout = 5_000
                            val input = DataInputStream(socket.getInputStream()); val output = DataOutputStream(socket.getOutputStream())
                            beginWire(input, output, peer.key, true)
                            sendJson(output, peer.key, notice)
                            readJson(input, peer.key).optString("Type") == "removed"
                        }
                    }.getOrDefault(false)
                    if (acknowledged) synchronized(lock) {
                        if (removalNotices[id] == link) {
                            removalNotices.remove(id)
                            save()
                        }
                    }
                }
            } finally {
                sendingNotices.set(false)
                synchronized(lock) {
                    signalHandler.removeCallbacks(noticeRetry)
                    if (running.get() && (pairwiseDepartures.isNotEmpty() || departures.isNotEmpty() || (!membershipRevoked && removalNotices.isNotEmpty())))
                        signalHandler.postDelayed(noticeRetry, 35_000L)
                }
            }
        }, "ClipVaultRemovalNotice").apply { isDaemon = true; start() }
    }

    private fun sendPairwiseDepartures() {
        val pending = synchronized(lock) { pairwiseDepartures.toList() }
        for (notice in pending) {
            val peer = parseLink(notice.link) ?: continue
            val acknowledged = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(peer.host, peer.port), 4_000)
                    socket.soTimeout = 5_000
                    val input = DataInputStream(socket.getInputStream()); val output = DataOutputStream(socket.getOutputStream())
                    beginWire(input, output, peer.key, true)
                    sendJson(output, peer.key, JSONObject()
                        .put("Type", "departure").put("DepartureId", notice.id)
                        .put("DepartureSender", notice.sender).put("DepartureKey", notice.senderKey)
                        .put("DepartureAt", notice.createdAt).put("DepartureReplacementKey", notice.replacementKey))
                    val ack = readJson(input, peer.key)
                    ack.optString("Type") == "departure-ack" && ack.optString("DepartureId") == notice.id
                }
            }.getOrDefault(false)
            if (acknowledged) synchronized(lock) {
                if (pairwiseDepartures.remove(notice)) save()
            }
        }
    }

    private fun sendDepartures() {
        val pending = synchronized(lock) { departures.toList() }
        for (departure in pending) {
            val peer = parseLink(departure.link) ?: continue
            // Advertise the former identity as revoked without introducing the new identity.
            val notice = JSONObject().put("Type", "manifest").put("MeshVersion", 1)
                .put("MeshDeparture", departure.device).put("Items", JSONArray()).put("AcceptText", false)
                .put("MeshRevoked", JSONArray(listOf(departure.device, departure.retiredKey)))
                .put("MeshRetired", JSONArray(listOf(departure.retiredKey)))
            val acknowledged = runCatching {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(peer.host, peer.port), 4_000)
                    socket.soTimeout = 5_000
                    val input = DataInputStream(socket.getInputStream()); val output = DataOutputStream(socket.getOutputStream())
                    beginWire(input, output, peer.key, true)
                    sendJson(output, peer.key, notice)
                    val response = readJson(input, peer.key)
                    response.optString("Type") == "manifest" &&
                        departure.device in readIds(response, "MeshRevoked")
                }
            }.getOrDefault(false)
            if (acknowledged) synchronized(lock) {
                if (departures.remove(departure)) save()
            }
        }
    }

    private fun checkManifest(remote: JSONObject) {
        if (remote.optString("Type") != "manifest") throw IOException("Invalid peer manifest")
    }
    private fun membershipChanged() {
        ClipVaultEvents.changed("paired")
        scheduleSyncSoon()
    }
    private fun remember(link: String, name: String, stamp: Instant, discovered: Boolean, manual: Boolean = false): Boolean {
        val peer = parseLink(link) ?: return false
        if (!allowed(peer)) return false
        val old = peers.firstOrNull { parseLink(it)?.id == peer.id }
        val keyMatch = peers.firstOrNull { parseLink(it)?.key?.contentEquals(peer.key) == true }
        if (old == null && keyMatch == null && peers.size >= 127) return false
        val previous = endpointTimes[peer.id]
        if (!manual && previous != null && (stamp < previous || (stamp == previous && old != null))) return false
        if (keyMatch != null && parseLink(keyMatch)?.let { it.id != peer.id && it.id != meshFingerprint(peer.key) } == true)
            return false
        if (old != null && old != link) peers.remove(old)
        if (keyMatch != null && keyMatch != link) {
            peers.remove(keyMatch)
            parseLink(keyMatch)?.id?.takeIf { it != peer.id }?.let {
                if (introduced.remove(it)) introduced.add(peer.id)
                endpointTimes.remove(it)
                names.remove(it)
            }
        }
        if (old != link) peers.add(link)
        endpointTimes[peer.id] = stamp
        val display = name.trim().take(60).filter { it.code >= 32 }
        val nameChanged = display.isNotEmpty() && names.put(peer.id, display) != display
        if (manual) introduced.remove(peer.id)
        else if (old == null && discovered) introduced.add(peer.id)
        return old != link || nameChanged || previous != stamp || manual
    }
    private fun mergeManifest(remote: JSONObject, direct: Pairing?) {
        val mesh = remote.optInt("MeshVersion") == 1
        val descriptors = if (mesh && remote.has("MeshPeers")) remote.getJSONArray("MeshPeers") else JSONArray()
        if (descriptors.length() > 128) throw IOException("Mesh membership exceeds limit")
        var changed = false
        var topologyChanged = false
        if (mesh) {
            val bans = readIds(remote, "MeshRevoked")
            val keys = readIds(remote, "MeshRetired")
            val rotateKey = bans.any { it !in revoked } && deviceId !in bans
            if ((revoked + bans).size > 4096 || (retired + keys).size + (if (rotateKey) 1 else 0) > 4096)
                throw IOException("Mesh history exceeds limit")
            val newBan = revoked.addAll(bans)
            val newKey = retired.addAll(keys)
            changed = newBan || newKey
            topologyChanged = changed
            if (deviceId in revoked) {
                membershipRevoked = true
                peers.clear()
                generation++
                save()
                membershipChanged()
                ClipVaultEvents.changed("mesh_removed")
                return
            }
            if (rotateKey) rotate()
            val removed = peers.filter { parseLink(it)?.let(::allowed) != true }
            peers.removeAll(removed.toSet())
            if (removed.isNotEmpty() && !rotateKey) generation++
            val now = Instant.now()
            for (i in 0 until descriptors.length()) {
                val record = descriptors.optJSONObject(i) ?: continue
                val link = record.optString("Link")
                val stamp = parseTime(record.optString("UpdatedAtUtc"))
                if (stamp == Instant.EPOCH && record.optString("UpdatedAtUtc") != Instant.EPOCH.toString()) continue
                if (stamp > now.plusSeconds(300)) continue
                val before = peers.toList()
                if (remember(link, record.optString("Name"), stamp, parseLink(link)?.id != direct?.id)) changed = true
                if (before != peers.toList()) topologyChanged = true
            }
        }
        val link = remote.optString("ReturnLink")
        val reciprocal = parseLink(link)
        if (reciprocal != null && (!mesh || reciprocal.id !in endpointTimes)) {
            val before = peers.toList()
            if (remember(link, remote.optString("DeviceName"), Instant.EPOCH, discovered = false)) changed = true
            if (before != peers.toList()) topologyChanged = true
        }
        if (mesh && mergeScope(remote)) topologyChanged = true
        if (changed) save()
        if (topologyChanged) membershipChanged()
        else if (changed) ClipVaultEvents.changed("paired")
    }
    private fun snapshot(): List<PeerClip> {
        val enabled = enabledKinds
        return ClipStore.open(app).peerSnapshot { (if (it == "Folder") "File" else it) in enabled }
    }
    private fun manifest(own: List<PeerClip>): JSONObject = synchronized(lock) {
        check(!membershipRevoked) { "Pair again to rejoin the trusted group" }
        val link = runCatching { currentLink() }.getOrNull()
        val records = JSONArray()
        fun addRecord(invitation: String, name: String, updated: Instant) {
            records.put(JSONObject().put("Link", invitation).put("Name", name).put("UpdatedAtUtc", updated.toString()))
        }
        for (saved in peers) {
            val peer = parseLink(saved) ?: continue
            addRecord(saved, names[peer.id].orEmpty(), endpointTimes[peer.id] ?: Instant.EPOCH)
        }
        if (link != null) addRecord(link, ourDeviceName(), Instant.now())
        JSONObject().apply {
            put("Type", "manifest"); put("ItemAppliedAckV1", true); put("BinaryMetadataV1", true); put("ReturnLink", link ?: JSONObject.NULL)
            put("TransferControlV1", true); put("ReceivePauses", JSONArray(receivePauses.manifestKeys()))
            put("DeviceName", ourDeviceName())
            put("DeviceType", if (app.resources.configuration.smallestScreenWidthDp >= 600) "tablet" else "phone")
            val scope = settings.load()
            put("AcceptText", allowsKind(scope, "Text"))
            put("AcceptImages", allowsKind(scope, "Image"))
            put("AcceptFiles", allowsKind(scope, "File"))
            scope.optJSONObject("SyncScope")?.let { put("SyncScope", it) }
            put("Items", JSONArray().apply { own.forEach { put(toJson(it, manifest = true)) } })
            put("MeshVersion", 1)
            put("MeshPeers", records)
            put("MeshRevoked", JSONArray(revoked.toList()))
            put("MeshRetired", JSONArray(retired.toList()))
        }
    }
    private fun toJson(item: PeerClip, manifest: Boolean): JSONObject = JSONObject().apply {
        put("Id", item.id); put("Kind", item.kind)
        put("UpdatedAt", item.updatedAt); put("Deleted", item.deleted)
        put("Purged", item.purged); put("ContentHash", item.contentHash ?: JSONObject.NULL)
        if (manifest) {
            put("HasPayload", item.hasPayload)
            put("StateHash", semanticStateHash(item))
        } else {
            put("Content", item.content); put("Pinned", item.pinned); put("SortOrder", item.sortOrder)
        }
    }
    private fun fromJson(obj: JSONObject): PeerClip = PeerClip(
        obj.getString("Id"), obj.optString("Kind", "Text"), obj.optString("Content", ""),
        obj.optBoolean("Pinned", false), obj.optBoolean("Deleted", false),
        obj.optBoolean("Purged", false), obj.optLong("SortOrder", 0),
        obj.optString("ContentHash", "").takeUnless { obj.isNull("ContentHash") || it.isBlank() },
        obj.optString("UpdatedAt", ""), null
    )
    private fun parseTime(text: String): Instant = try { Instant.parse(text) } catch (_: Exception) {
        try { OffsetDateTime.parse(text).toInstant() } catch (_: Exception) { Instant.EPOCH }
    }
    private fun semanticStateHash(item: PeerClip): String {
        fun digest(value: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
        return digest(listOf(item.kind, digest(item.content), item.contentHash?.lowercase(java.util.Locale.ROOT).orEmpty(),
            if (item.pinned) "1" else "0", if (item.deleted) "1" else "0", if (item.purged) "1" else "0",
            item.sortOrder.toString()).joinToString("\n"))
    }
    private fun sendNewer(input: DataInputStream, output: DataOutputStream, key: ByteArray, own: List<PeerClip>, remote: JSONObject, transfer: TransferPeer): Int {
        val rows = remote.optJSONArray("Items") ?: throw IOException("Peer manifest missing items")
        if (rows.length() > 200_000) throw IOException("Peer manifest exceeds item limit")
        val indexed = HashMap<String, JSONObject>()
        val hashes = HashSet<String>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            indexed[row.optString("Id")] = row
            if (row.optString("Kind") == "Text" && !row.optBoolean("Deleted") && !row.optBoolean("Purged"))
                row.optString("ContentHash").takeIf { it.isNotBlank() }?.let { hashes.add(it.uppercase()) }
        }
        var sent = 0
        for (item in own) {
            if (!allowsKind(item.kind)) continue
            val accepted = when (item.kind) {
                "Text" -> remote.optBoolean("AcceptText", false)
                "Image" -> remote.optBoolean("AcceptImages", true)
                "File", "Folder" -> remote.optBoolean("AcceptFiles", true)
                else -> false
            }
            if (!accepted) continue
            if (remoteReceivePaused(item, remote)) continue
            val exists = indexed[item.id]
            val sameState = exists != null && exists.optString("StateHash").takeIf { it.isNotBlank() } == semanticStateHash(item) &&
                (item.kind == "Text" || item.deleted || item.purged ||
                 !item.contentHash.isNullOrEmpty() && exists.optBoolean("HasPayload"))
            if (exists != null) {
                val remoteTime = parseTime(exists.optString("UpdatedAt", ""))
                val fresh = parseTime(item.updatedAt).isAfter(remoteTime)
                val repair = item.kind != "Text" && !item.deleted && !item.purged &&
                    item.hasPayload && !exists.optBoolean("HasPayload", false) &&
                    !parseTime(item.updatedAt).isBefore(remoteTime)
                if (!fresh && !repair) continue
            } else if (item.kind == "Text" && !item.deleted && !item.purged &&
                (item.contentHash?.uppercase()?.let { it in hashes } == true)) continue
            reserve(transfer, item.id, "upload")?.use { reservation ->
                val metadataOnly = remote.optBoolean("BinaryMetadataV1") && item.kind != "Text" &&
                    !item.deleted && !item.purged && exists != null && exists.optString("Kind") == item.kind &&
                    // A trashed item can still hold the verified private payload.
                    !exists.optBoolean("Purged") && exists.optBoolean("HasPayload") && !item.contentHash.isNullOrEmpty() &&
                    item.contentHash.equals(exists.optString("ContentHash").takeUnless { exists.isNull("ContentHash") }, ignoreCase = true)
                if (sendItem(input, output, key, item, metadataOnly, transfer)) {
                    reservation.completed = true
                    if (!sameState) sent++
                }
            }
        }
        return sent
    }
    private fun sendItem(input: DataInputStream, output: DataOutputStream, key: ByteArray, item: PeerClip, metadataOnly: Boolean, transfer: TransferPeer): Boolean {
        var path: File? = null
        var temp: File? = null
        var transferId: String? = null
        var succeeded = false
        try {
            if (!metadataOnly && !item.purged && !item.deleted && item.kind != "Text") {
                path = item.path?.let { File(it) }?.takeIf { it.exists() } ?: return false
                if (item.kind == "Folder") {
                    temp = File.createTempFile("clipvault-p2p-", ".zip", app.cacheDir)
                    zipFolder(path, temp)
                    path = temp
                }
            }
            val length = path?.length() ?: 0L
            if (length > MAX_BINARY) throw IOException("File exceeds P2P limit of 5 GB")
            val started = System.nanoTime()
            val digest = path?.let(::payloadHash)
            val operationToken = if (path != null && transfer.controls) java.util.UUID.randomUUID().toString().replace("-", "") else null
            var transferred = 0L
            var reportedAt = 0L
            if (path != null) {
                transferId = "upload:${item.id}:$started"
                beginTransfer(transferId, transfer, item, "upload", length, started, operationToken, digest)
            }
            val packet = JSONObject().put("Type", "item").put("Item", toJson(item, manifest = false))
                .put("Length", length).put("MetadataOnly", metadataOnly)
            if (path != null) packet.put("PayloadSha256", digest)
            if (operationToken != null) packet.put("TransferToken", operationToken)
            sendJson(output, key, packet)
            if (operationToken != null) {
                val ready = readJson(input, key)
                if (ready.optString("TransferToken") != operationToken) throw IOException("Invalid receive readiness token")
                if (ready.optString("Type") == "payload-cancelled") {
                    synchronized(transferLock) { transferJobs[transferId]?.cancelled = true }
                    return false
                }
                if (ready.optString("Type") != "payload-ready") throw IOException("Receiver did not accept payload")
            }
            path?.inputStream()?.buffered()?.use { stream ->
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    sendFrame(output, key, buffer.copyOf(n), item.id.lowercase() + ":" + transferred)
                    transferred += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - reportedAt > 230 || transferred == length) {
                        reportedAt = now
                        publishProgress(transfer, "upload", item, transferred, length, started)
                    }
                }
            }
            if (transferred != length) throw IOException("File changed during transfer")
            var applied = true
            if (path != null || transfer.appliedAck) {
                val ack = readJson(input, key)
                if (ack.optString("Type") != (if (path != null) "payload-ok" else "item-result") || ack.optJSONObject("Item")?.optString("Id") != item.id ||
                    (path != null && !ack.optString("PayloadSha256").equals(packet.optString("PayloadSha256"), ignoreCase = true)) ||
                    (transfer.appliedAck && !ack.has("Applied")))
                    throw IOException("Receiver did not verify the transferred payload")
                if (transfer.appliedAck) applied = ack.optBoolean("Applied")
            }
            synchronized(transferLock) {
                val job = transferId?.let { transferJobs[it] }
                if (job?.cancelled == true) throw IOException("Upload stopped before completion")
                job?.committed = true
                succeeded = true
            }
            return applied
        } finally {
            transferId?.let { finishTransfer(it, succeeded) }
            temp?.delete()
        }
    }
    private fun zipFolder(directory: File, target: File) = FolderArchive.zip(directory, target, MAX_BINARY)

    private fun receiveItems(input: DataInputStream, output: DataOutputStream, key: ByteArray, transfer: TransferPeer): Int {
        var received = 0
        while (true) {
            val packet = readJson(input, key)
            if (packet.optString("Type") == "done") return received
            if (packet.optString("Type") != "item" || !packet.has("Item")) throw IOException("Invalid transfer")
            val length = packet.getLong("Length")
            if (length < 0 || length > MAX_BINARY) throw IOException("Invalid P2P file size")
            val item = fromJson(packet.getJSONObject("Item"))
            val binaryPayload = item.kind != "Text" && !item.purged && !item.deleted && !packet.optBoolean("MetadataOnly")
            val expectedHash = packet.optString("PayloadSha256")
            if (binaryPayload && !expectedHash.matches(Regex("[0-9a-fA-F]{64}"))) throw IOException("Missing protocol 2 payload digest")
            if (!binaryPayload && length != 0L) throw IOException("Unexpected item payload")
            if (packet.optBoolean("MetadataOnly") && (item.kind == "Text" || item.purged || item.deleted))
                throw IOException("Invalid binary metadata update")
            val paused = receivePaused(item, expectedHash)
            val controlled = binaryPayload && transfer.controls
            val operationToken = packet.optString("TransferToken").takeIf { it.matches(Regex("[0-9a-f]{32}")) }
            if (controlled && operationToken == null) throw IOException("Missing payload operation token")
            val reservation = if (allowsKind(item.kind) && !paused) reserve(transfer, item.id, "download") else null
            if (reservation == null) {
                if (controlled) {
                    sendJson(output, key, JSONObject().put("Type", "payload-cancelled").put("TransferToken", operationToken))
                    continue
                }
                if (paused && binaryPayload) throw IOException("Payload reception paused until manual retry")
                if (binaryPayload) {
                    readPayload(input, key, length, item.id, expectedHash) { _, _ -> }
                    sendJson(output, key, payloadAcknowledgement(item.id, expectedHash).put("Applied", false))
                }
                else if (transfer.appliedAck) sendJson(output, key, JSONObject().put("Type", "item-result")
                    .put("Item", JSONObject().put("Id", item.id)).put("Applied", false))
                continue
            }
            val started = System.nanoTime()
            var reportedAt = 0L
            val binary = item.kind != "Text" && !item.purged && !item.deleted
            val metadataOnly = packet.optBoolean("MetadataOnly")
            val id = "download:${item.id}:$started"
            var staged: File? = null
            var succeeded = false
            var changed = true
            try {
                if (metadataOnly && (!binary || length != 0L)) throw IOException("Invalid binary metadata update")
                if (binary && !metadataOnly) {
                    beginTransfer(id, transfer, item, "download", length, started, operationToken, expectedHash)
                    staged = File.createTempFile("clipvault-peer-recv-", ".bin", app.cacheDir)
                    staged.outputStream().buffered().use { sink ->
                        if (controlled) sendJson(output, key, JSONObject().put("Type", "payload-ready").put("TransferToken", operationToken))
                        readPayload(input, key, length, item.id, expectedHash) { bytes, remaining ->
                            if (receivePaused(item, expectedHash)) {
                                stopTransfers(id)
                                throw IOException("Payload paused until manual retry")
                            }
                            sink.write(bytes)
                            val now = SystemClock.elapsedRealtime()
                            if (now - reportedAt > 230 || remaining == 0L) {
                                reportedAt = now
                                publishProgress(transfer, "download", item, length - remaining, length, started)
                            }
                        }
                    }
                } else if (length != 0L) throw IOException("Unexpected item payload")
                if (receivePaused(item, expectedHash)) {
                    stopTransfers(id)
                    throw IOException("Payload paused until manual retry")
                }
                val commitReceive: ((() -> Boolean) -> Boolean)? = if (binary && !metadataOnly) ({ commit ->
                    synchronized(transferLock) {
                        val job = transferJobs[id]
                        if (job == null || job.cancelled || receivePaused(item, expectedHash))
                            throw IOException("Reception stopped before import commitment")
                        commit().also { if (it) job.committed = true }
                    }
                }) else null
                if (allowsKind(item.kind) && ClipStore.open(app).applyPeer(item, staged, allowsKind("Text"), commitReceive = commitReceive,
                        semanticChange = { changed = it })) {
                    reservation.completed = true
                    if (changed) { received++; ClipVaultEvents.changed("items") }
                    succeeded = true
                }
                if (binary && !metadataOnly) sendJson(output, key, payloadAcknowledgement(item.id, expectedHash).put("Applied", succeeded && changed))
                else if (transfer.appliedAck) sendJson(output, key, JSONObject().put("Type", "item-result")
                    .put("Item", JSONObject().put("Id", item.id)).put("Applied", succeeded && changed))
            } finally {
                if (binary && !metadataOnly) finishTransfer(id, succeeded)
                staged?.delete()
                reservation.close()
            }
        }
    }
    private fun payloadAcknowledgement(id: String, digest: String) = JSONObject().put("Type", "payload-ok")
        .put("Item", JSONObject().put("Id", id)).put("PayloadSha256", digest)

    private fun payloadHash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun readPayload(input: DataInputStream, key: ByteArray, length: Long, itemId: String, expectedHash: String,
        consume: (ByteArray, Long) -> Unit) {
        var remaining = length
        val digest = MessageDigest.getInstance("SHA-256")
        while (remaining > 0) {
            val bytes = readFrame(input, key, itemId.lowercase() + ":" + (length - remaining))
            if (bytes.isEmpty() || bytes.size > CHUNK || bytes.size > remaining)
                throw IOException("Invalid P2P binary chunk")
            digest.update(bytes)
            remaining -= bytes.size
            consume(bytes, remaining)
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expectedHash, ignoreCase = true)) throw IOException("Transferred payload integrity check failed")
    }

    private fun peerLabel(id: String, address: String, advertisedName: String = ""): String {
        val name = synchronized(lock) { names[id] } ?: advertisedName.trim().take(60).filter { it.code >= 32 }
        return if (name.isBlank()) address else "$name · $address"
    }

    private data class TransferPeer(val id: String, val label: String, val socket: Socket, val started: Long = System.nanoTime(), val controls: Boolean = false, val appliedAck: Boolean = false)
    private data class TransferKey(val peer: String, val item: String, val direction: String)
    private val transferLock = Any()
    private data class TransferJob(val key: TransferKey, val socket: Socket, val item: PeerClip,
        val version: String, val token: String, val controls: Boolean, var cancelled: Boolean = false, var committed: Boolean = false)
    private val transferJobs = mutableMapOf<String, TransferJob>()
    private val pausedTransfers = linkedSetOf<TransferKey>()
    private val recentTransferJobs = linkedMapOf<String, TransferJob>()
    private val transferTokens = mutableMapOf<Pair<String, String>, String>()

    private fun beginTransfer(id: String, peer: TransferPeer, item: PeerClip, direction: String, length: Long, started: Long,
        token: String? = null, digest: String? = null) {
        synchronized(transferLock) {
            val nonce = token ?: java.util.UUID.randomUUID().toString().replace("-", "")
            if (transferTokens.containsKey(peer.id to nonce)) throw IOException("Reused payload operation token")
            while (recentTransferJobs.size >= 3072) {
                val old = recentTransferJobs.entries.firstOrNull { it.key !in transferJobs } ?: break
                transferTokens.remove(old.value.key.peer to old.value.token); recentTransferJobs.remove(old.key)
            }
            val job = TransferJob(TransferKey(peer.id, item.id, direction), peer.socket, item,
                payloadVersion(item, digest), nonce, peer.controls && token != null)
            transferJobs[id] = job; recentTransferJobs[id] = job; transferTokens[peer.id to nonce] = id
            publishProgress(peer, direction, item, 0, length, started)
        }
    }

    private fun finishTransfer(id: String, succeeded: Boolean) {
        synchronized(transferLock) {
            val job = transferJobs.remove(id) ?: return
            if (succeeded) job.committed = true
            val state = when {
                succeeded -> ClipVaultEvents.State.COMPLETE
                job.cancelled -> ClipVaultEvents.State.CANCELLED
                else -> ClipVaultEvents.State.FAILED
            }
            ClipVaultEvents.finished(id, state)
        }
    }

    fun stopTransfers(id: String? = null) {
        val stopped = synchronized(transferLock) {
            val selected = transferJobs.filter { (key, job) -> !job.cancelled && !job.committed && (id == null || id == key) }.toMap()
            val jobs = transferJobs.filter { (key, job) -> !job.cancelled && !job.committed &&
                (key in selected || job.key.direction == "download" && selected.values.any {
                    it.key.direction == "download" && it.item.id == job.item.id && it.version == job.version }) }
            jobs.forEach { (key, job) ->
                job.cancelled = true
                if (job.key.direction == "upload") pausedTransfers.add(job.key)
                else runCatching { receivePauses.block(job.item.id, job.item.kind, job.version) }
                    .onFailure { lastError = "Could not persist transfer pause: ${it.message}" }
                ClipVaultEvents.stopping(key)
                runCatching { job.socket.close() }
            }
            jobs.values.toList()
        }
        stopped.forEach { if (it.controls) sendTransferCancel(it) }
    }

    private fun payloadVersion(item: PeerClip, digest: String? = null): String =
        item.contentHash?.takeIf { it.isNotBlank() } ?: digest?.takeIf { it.isNotBlank() } ?: "revision:${parseTime(item.updatedAt)}"
    private fun receivePaused(item: PeerClip, digest: String? = null): Boolean = !item.deleted && !item.purged &&
        receivePauses.isPaused(item.id, item.kind, payloadVersion(item, digest))
    private fun remoteReceivePaused(item: PeerClip, manifest: JSONObject): Boolean {
        if (item.deleted || item.purged || item.kind !in setOf("File", "Folder", "Image")) return false
        val entries = manifest.optJSONArray("ReceivePauses") ?: return false
        val version = item.contentHash?.takeIf { it.isNotBlank() }
        val key = version?.let { TransferPausePolicy.key(item.id, item.kind, it) }
        return (0 until minOf(entries.length(), 2048)).any { entries.optString(it) == "*" || key != null && entries.optString(it) == key }
    }
    private fun sendTransferCancel(job: TransferJob) {
        Thread({
            repeat(2) {
                val invitation = synchronized(lock) { peers.firstOrNull { parseLink(it)?.id == job.key.peer } } ?: return@Thread
                val peer = parseLink(invitation) ?: return@Thread
                val delivered = runCatching {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(peer.host, peer.port), 4_000); socket.soTimeout = 4_000
                        val input = DataInputStream(socket.getInputStream()); val output = DataOutputStream(socket.getOutputStream())
                        beginWire(input, output, peer.key, true)
                        sendJson(output, peer.key, JSONObject().put("Type", "transfer-cancel")
                            .put("ReturnLink", currentLink()).put("TransferToken", job.token)
                            .put("Item", JSONObject().put("Id", job.item.id)))
                        val ack = readJson(input, peer.key)
                        ack.optString("Type") == "transfer-cancel-ack" && ack.optString("TransferToken") == job.token
                    }
                }.getOrDefault(false)
                if (delivered) return@Thread
            }
        }, "ClipVaultTransferCancel").apply { isDaemon = true; start() }
    }
    private fun acceptTransferCancel(packet: JSONObject, output: DataOutputStream, key: ByteArray) {
        val peer = parseLink(packet.optString("ReturnLink")) ?: throw IOException("Missing cancellation identity")
        val trusted = synchronized(lock) { allowed(peer) && peers.mapNotNull(::parseLink).any {
            it.id == peer.id && java.security.MessageDigest.isEqual(it.key, peer.key) } }
        val token = packet.optString("TransferToken")
        if (!trusted || !token.matches(Regex("[0-9a-f]{32}"))) throw IOException("Unauthorized cancellation notice")
        val item = packet.optJSONObject("Item")?.optString("Id")
        var job: TransferJob? = null
        val id = synchronized(transferLock) {
            transferTokens[peer.id to token]?.takeIf { id ->
                val found = recentTransferJobs[id]
                if (found != null && found.item.id == item && !found.committed) {
                    if (transferJobs[id] === found) {
                        found.cancelled = true; job = found
                        runCatching { found.socket.close() }
                    }
                    true
                } else false
            }
        }
        if (id != null) ClipVaultEvents.cancelledByPeer(id)
        sendJson(output, key, JSONObject().put("Type", "transfer-cancel-ack").put("TransferToken", token))
    }

    private val inFlight = mutableSetOf<TransferKey>()
    private val completed = linkedMapOf<TransferKey, Long>()
    private inner class Reservation(private val key: TransferKey) : AutoCloseable {
        var completed = false
        override fun close() = synchronized(transferLock) {
            inFlight.remove(key)
            if (completed) {
                this@PeerSyncManager.completed.remove(key)
                this@PeerSyncManager.completed[key] = System.nanoTime()
                if (this@PeerSyncManager.completed.size > 4096)
                    this@PeerSyncManager.completed.remove(this@PeerSyncManager.completed.keys.first())
            }
        }
    }
    private fun reserve(peer: TransferPeer, item: String, direction: String): Reservation? = synchronized(transferLock) {
        val key = TransferKey(peer.id, item, direction)
        if (key in pausedTransfers || key in inFlight || (completed[key]?.let { it >= peer.started } == true)) return@synchronized null
        inFlight.add(key)
        Reservation(key)
    }

    private val wireChannels = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any, WireV2>())
    private fun beginWire(input: DataInputStream, output: DataOutputStream, key: ByteArray, client: Boolean) {
        val channel = WireV2.handshake(input, output, key, client)
        wireChannels[input] = channel; wireChannels[output] = channel
    }

    private fun sendJson(output: DataOutputStream, key: ByteArray, json: JSONObject) =
        sendFrame(output, key, json.toString().toByteArray(Charsets.UTF_8))
    private fun readJson(input: DataInputStream, key: ByteArray): JSONObject =
        JSONObject(String(readFrame(input, key), Charsets.UTF_8))
    private fun sendFrame(output: DataOutputStream, key: ByteArray, plain: ByteArray, context: String = "") {
        if (plain.size > MAX_FRAME - 28) throw IOException("P2P packet too large")
        val frame = (wireChannels[output] ?: throw IOException("Protocol 2 session required")).seal(plain, context)
        output.writeInt(frame.size); output.write(frame); output.flush()
    }
    private fun readFrame(input: DataInputStream, key: ByteArray, context: String = ""): ByteArray {
        val length = input.readInt()
        if (length !in 28..MAX_FRAME) throw IOException("Invalid protocol 2 encrypted packet")
        val frame = ByteArray(length); input.readFully(frame)
        return (wireChannels[input] ?: throw IOException("Protocol 2 session required")).open(frame, context)
    }
    private fun report(result: SyncResult) {
        lastResult = result
        lastError = result.error
        if (result.success) {
            synchronized(lock) {
                settings.save(settings.load().put("LastSync", Instant.now().toString())
                    .put("Sent", result.sent).put("Received", result.received))
            }
        }
        onResult?.invoke(result)
        ClipVaultEvents.changed("peer_result")
    }
}

/** Encrypted Android Keystore persistence for all pairing keys and links. */
private class PeerSecretSettings(context: Context) {
    private val prefs = context.getSharedPreferences("clipvault_peer_secure", Context.MODE_PRIVATE)
    private val alias = "clipvault_p2p_v1"
    private var cached: String? = null
    @Synchronized fun load(): JSONObject {
        cached?.let { return JSONObject(it) }
        val iv = prefs.getString("iv", null)
        val body = prefs.getString("body", null)
        if (iv == null && body == null) return JSONObject()
        check(iv != null && body != null) { "Trusted device settings are incomplete" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.DEFAULT)))
        val decoded = String(cipher.doFinal(Base64.decode(body, Base64.DEFAULT)), Charsets.UTF_8)
        return JSONObject(decoded).also { cached = decoded }
    }
    @Synchronized fun save(state: JSONObject) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val serialized = state.toString()
        val bytes = cipher.doFinal(serialized.toByteArray(Charsets.UTF_8))
        check(prefs.edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("body", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()) {
            "Could not save trusted device settings"
        }
        cached = serialized
    }
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return generator.generateKey()
    }
}
