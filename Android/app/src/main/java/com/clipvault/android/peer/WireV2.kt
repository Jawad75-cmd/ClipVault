package com.clipvault.android.peer

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** CVP2 frames exclude the four-byte network length prefix. One instance owns one connection. */
class WireV2(pairingKey: ByteArray, clientNonce: ByteArray, serverNonce: ByteArray, client: Boolean) {
    private val cn = clientNonce.copyOf()
    private val sn = serverNonce.copyOf()
    private val sendDirection = if (client) 0 else 1
    private val receiveDirection = 1 - sendDirection
    private val sendKey: ByteArray
    private val receiveKey: ByteArray
    private val sendLock = Any()
    private val receiveLock = Any()
    private var sendSequence = 0L
    private var receiveSequence = 0L
    private var sendExhausted = false
    private var receiveExhausted = false

    init {
        require(pairingKey.size == 32) { "Pairing key must be 32 bytes" }
        require(cn.size == 32 && sn.size == 32) { "Session nonces must be 32 bytes" }
        val master = hmac(pairingKey, "ClipVault-Wire-v2\u0000".toByteArray(Charsets.US_ASCII) + cn + sn)
        val forward = hmac(master,"client-to-server".toByteArray(Charsets.US_ASCII))
        val reverse = hmac(master,"server-to-client".toByteArray(Charsets.US_ASCII))
        sendKey = if (client) forward else reverse
        receiveKey = if (client) reverse else forward
    }

    fun seal(plain: ByteArray, context: String = ""): ByteArray = synchronized(sendLock) {
        if (plain.size > MAX_FRAME - 28) throw IOException("Protocol 2 frame exceeds 4 MiB")
        if (sendExhausted) throw IOException("Protocol 2 sequence exhausted")
        val nonce = nonce(sendSequence)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(sendKey,"AES"),GCMParameterSpec(128,nonce))
        cipher.updateAAD(aad(sendDirection,sendSequence,context))
        val encrypted = cipher.doFinal(plain)
        val frame = nonce + encrypted.copyOfRange(encrypted.size-16,encrypted.size) + encrypted.copyOfRange(0,encrypted.size-16)
        if (sendSequence == -1L) sendExhausted = true else sendSequence++
        frame
    }

    fun open(frame: ByteArray, context: String = ""): ByteArray = synchronized(receiveLock) {
        if (frame.size !in 28..MAX_FRAME) throw IOException("Invalid protocol 2 frame length")
        if (receiveExhausted) throw IOException("Protocol 2 sequence exhausted")
        val nonce = nonce(receiveSequence)
        if (!MessageDigest.isEqual(nonce,frame.copyOfRange(0,12))) throw IOException("Protocol 2 frame out of sequence")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(receiveKey,"AES"),GCMParameterSpec(128,nonce))
        cipher.updateAAD(aad(receiveDirection,receiveSequence,context))
        val plain = cipher.doFinal(frame.copyOfRange(28,frame.size) + frame.copyOfRange(12,28))
        if (receiveSequence == -1L) receiveExhausted = true else receiveSequence++
        plain
    }

    private fun aad(direction: Int, sequence: Long, context: String): ByteArray =
        SIGNATURE + cn + sn + byteArrayOf(direction.toByte()) + ByteBuffer.allocate(8).putLong(sequence).array() + context.toByteArray(Charsets.UTF_8)

    companion object {
        const val MAX_FRAME = 4 * 1024 * 1024
        private val SIGNATURE = "CVP2".toByteArray(Charsets.US_ASCII)
        private fun nonce(sequence: Long) = ByteBuffer.allocate(12).putInt(0).putLong(sequence).array()
        private fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key,"HmacSHA256")); doFinal(data)
        }
        /** Socket owners set the five/ten second read deadline before entering this exchange. */
        fun handshake(input: DataInputStream, output: DataOutputStream, key: ByteArray, client: Boolean): WireV2 {
            fun readHello(): ByteArray {
                val signature = ByteArray(4)
                try { input.readFully(signature) } catch (e: IOException) { throw IOException("Protocol 2 required; update both devices",e) }
                if (!signature.contentEquals(SIGNATURE)) throw IOException("Protocol 2 required; update both devices")
                return ByteArray(32).also { input.readFully(it) }
            }
            fun writeHello(nonce: ByteArray) { output.write(SIGNATURE); output.write(nonce); output.flush() }
            val local = ByteArray(32).also { SecureRandom().nextBytes(it) }
            return if (client) {
                writeHello(local)
                WireV2(key,local,readHello(),true)
            } else {
                val remote = readHello()
                writeHello(local)
                WireV2(key,remote,local,false)
            }
        }
    }
}
