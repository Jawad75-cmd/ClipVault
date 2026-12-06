package com.clipvault.android

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import com.clipvault.android.data.ClipStore
import com.clipvault.android.peer.PeerSyncManager
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.io.DataInputStream
import java.io.DataOutputStream
import com.clipvault.android.peer.WireV2
import org.json.JSONObject
import org.json.JSONArray

/** Real transport tests, isolated from the normal application and all LAN peers. */
class BatchTwoInstrumentation : Instrumentation() {
    private var arguments = Bundle()
    private val ids = (1..4).map { "22222222-2222-4222-8222-${it.toString().padStart(12, '0')}" }
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); this.arguments = arguments ?: Bundle(); start() }
    private fun await(label: String, timeout: Long = 20000, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < until) { "Timed out: $label" }
            Thread.sleep(100)
        }
    }
    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream -> val bytes = ByteArray(65536); while (true) { val n = stream.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) } }
        return digest.digest().joinToString("") { "%02X".format(it) }
    }
    private fun tree(root: File) = root.walkTopDown().filter { it != root }.map {
        it.relativeTo(root).invariantSeparatorsPath + if (it.isDirectory) "/" else ":" + hash(it)
    }.sorted().toList()
    private fun requireClosed(socket: Socket) {
        if (!socket.isConnected) return
        socket.soTimeout = 1000
        try { check(socket.getInputStream().read() == -1) { "Idle socket remained open or exposed data" } }
        catch (error: SocketTimeoutException) { throw AssertionError("Idle socket remained open after deadline", error) }
        catch (_: IOException) { /* A TCP reset also proves that the server closed the connection. */ }
    }
    private fun slowAuthenticatedPayload(peer: PeerSyncManager, returnLink: String, store: ClipStore) {
        val key = (peer.javaClass.getDeclaredField("hostKey").apply { isAccessible = true }.get(peer) as ByteArray).copyOf()
        val id = "22222222-2222-4222-8222-000000000006"
        val bytes = ByteArray(49152 * 2) { (it % 241).toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        Socket("127.0.0.1", 49921).use { socket ->
            socket.soTimeout = 15000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            val channel = WireV2.handshake(input, output, key, true)
            fun write(data: ByteArray, context: String = "") {
                val frame = channel.seal(data, context)
                output.writeInt(frame.size); output.write(frame); output.flush()
            }
            fun read(): JSONObject {
                val length = input.readInt(); check(length in 28..WireV2.MAX_FRAME)
                val frame = ByteArray(length).also { input.readFully(it) }
                return JSONObject(String(channel.open(frame), Charsets.UTF_8))
            }
            fun json(packet: JSONObject) = write(packet.toString().toByteArray(Charsets.UTF_8))
            json(JSONObject().put("Type", "manifest").put("ReturnLink", returnLink).put("MeshVersion", 1)
                .put("Items", JSONArray()).put("AcceptText", false).put("AcceptImages", false).put("AcceptFiles", false))
            check(read().getString("Type") == "manifest")
            check(peer.testConnectionCounts().second == 0) { "Valid handshake retained pending reservation" }
            json(JSONObject().put("Type", "item").put("Length", bytes.size).put("PayloadSha256", digest)
                .put("Item", JSONObject().put("Id", id).put("Kind", "File").put("Content", "slow-valid.bin")
                    .put("ContentHash", "fixture-slow-semantic").put("UpdatedAt", Instant.now().toString())))
            write(bytes.copyOfRange(0, 49152), "$id:0")
            Thread.sleep(6200) // Longer than the five-second pre-auth deadline, shorter than authenticated read timeout.
            write(bytes.copyOfRange(49152, bytes.size), "$id:49152")
            val acknowledgement = read()
            check(acknowledgement.getString("Type") == "payload-ok" && acknowledgement.getString("PayloadSha256") == digest)
            json(JSONObject().put("Type", "done"))
            check(read().getString("Type") == "done")
            check(File(store.get(id)!!.path!!).readBytes().contentEquals(bytes)) { "Slow authenticated payload differs" }
        }
        await("slow authenticated connection releases reservation") { peer.testConnectionCounts() == Pair(0, 0) }
    }
    override fun onStart() = runSuite(this, this.arguments)
    fun runSuite(runner: Instrumentation, arguments: Bundle) {
        val targetContext = runner.targetContext
        val result = Bundle()
        var manager: PeerSyncManager? = null
        var wakeLock: android.os.PowerManager.WakeLock? = null
        try {
            check(targetContext.packageName == "com.clipvault.android.batchonetest") { "Isolated package required" }
            check(android.os.Build.MODEL == "SM-G770F") { "Only SM-G770F is authorized" }
            wakeLock = targetContext.getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ClipVault:isolated-transport-test")
            wakeLock.acquire(180_000)
            val link = arguments.getString("windowsLink") ?: error("windowsLink required")
            val pairing = PeerSyncManager.parseLink(link) ?: error("Invalid fixture link")
            check(pairing.host == "127.0.0.1" && pairing.port == 49923) { "Only loopback fixture is permitted" }
            targetContext.getSharedPreferences("clipvault_peer_secure", 0).edit().clear().commit()
            val store = ClipStore.open(targetContext)
            store.writableDatabase.delete("clips", null, null)
            store.writableDatabase.delete("peer_tombstones", null, null)
            val peer = PeerSyncManager.openForTests(targetContext, 49921)
            manager = peer
            peer.start()
            val listenerField = peer.javaClass.getDeclaredField("server").apply { isAccessible = true }
            val listener = listenerField.get(peer) as java.net.ServerSocket
            check(listener.inetAddress.hostAddress == "127.0.0.1") { "Isolated listener bound ${listener.localSocketAddress}, expected IPv4 127.0.0.1" }
            check(peer.pair(link).success) { "Initial pair/transfer failed: ${peer.lastError}" }
            ids.forEach { id -> check(store.get(id) != null) { "Missing Windows item $id" } }
            val big = File(store.get(ids[0])!!.path!!)
            check(big.length() == 49152L * 7 + 173)
            big.inputStream().buffered().use { input -> repeat(big.length().toInt()) { offset ->
                check(input.read() == ((offset * 31 + 7) and 255)) { "Large payload differs at $offset" }
            } }
            check(File(store.get(ids[1])!!.path!!).length() == 0L) { "Empty file changed" }
            val folder = File(store.get(ids[2])!!.path!!)
            val emptyHash = MessageDigest.getInstance("SHA-256").digest(byteArrayOf()).joinToString("") { "%02X".format(it) }
            val textHash = MessageDigest.getInstance("SHA-256").digest("folder payload bytes".toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }
            check(tree(folder) == listOf("empty/", "nested/", "nested/فارغ/", "مرحبا مساحة/", "مرحبا مساحة/data.txt:$textHash", "مرحبا مساحة/zero.bin:$emptyHash").sorted()) { "Folder structure changed: ${tree(folder)}" }
            check(File(store.get(ids[3])!!.path!!).listFiles()!!.isEmpty()) { "Empty root folder changed" }

            // Clients deliberately send no CVP2 prefix. Admission and deadlines must bound resources.
            val sockets = mutableListOf<Socket>()
            var peakPending = 0
            try {
                repeat(24) {
                    runCatching { Socket().also { socket -> sockets.add(socket); socket.connect(InetSocketAddress("127.0.0.1", 49921), 800) } }
                    val counts = peer.testConnectionCounts()
                    peakPending = maxOf(peakPending, counts.second)
                    check(counts.first in 0..8 && counts.second in 0..4) { "Admission overflow $counts" }
                }
                Thread.sleep(200)
                peakPending = maxOf(peakPending, peer.testConnectionCounts().second)
                check(peakPending > 0 && sockets.count { it.isConnected } >= 4) { "Flood did not exercise pending handshakes" }
                try { await("idle sockets expire", 12000) { peer.testConnectionCounts() == Pair(0, 0) } }
                catch (error: Throwable) {
                    val stacks = Thread.getAllStackTraces().filterKeys { it.name.startsWith("ClipVaultPeer") || it.name.startsWith("ClipVaultHandshake") }
                        .entries.joinToString("\n") { (thread, stack) -> thread.name + ": " + stack.joinToString(" <- ") }
                    throw IllegalStateException("Pending cleanup counts=${peer.testConnectionCounts()}\n$stacks", error)
                }
                sockets.forEach(::requireClosed)
            } finally { sockets.forEach { runCatching { it.close() } } }

            // Metadata version advance forces Android's actual file/ZIP send path back to Windows.
            val time = Instant.now().plusSeconds(2).toString()
            ids.forEach { id -> store.writableDatabase.execSQL("UPDATE clips SET updated_at=?,content_hash=? WHERE id=?", arrayOf(time, "fixture-return-$id", id)) }
            check(peer.syncAll().success) { "Android return transfer failed: ${peer.lastError}" }
            val recoveryId = "22222222-2222-4222-8222-000000000005"
            await("Windows initiated inbound recovery transfer", 45000) { store.get(recoveryId) != null }
            check(File(store.get(recoveryId)!!.path!!).readText() == "inbound recovery")
            await("recovery connection completes") { peer.testConnectionCounts() == Pair(0, 0) }
            slowAuthenticatedPayload(peer, link, store)
            val stopPending = Socket("127.0.0.1", 49921)
            try {
                await("pending socket admitted") { peer.testConnectionCounts().second > 0 }
                peer.stop()
                await("stop releases resources") { peer.testConnectionCounts() == Pair(0, 0) }
                requireClosed(stopPending)
            } finally { stopPending.close() }
            result.putString("stream", "PASS: Batch Two real Windows-Android multi-chunk/empty-file/folder round trip, SHA-256/tree, idle admission deadline and inbound recovery; real authenticated phone listener accepts a multi-chunk payload paused 6.2 seconds after authentication\n")
            runner.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("stream", "FAIL: ${error.stackTraceToString()}\n")
            runner.finish(Activity.RESULT_CANCELED, result)
        } finally { manager?.stop(); wakeLock?.takeIf { it.isHeld }?.release() }
    }
}
