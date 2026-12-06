package com.clipvault.android.peer

/** Reservations cover the socket's full lifetime, including unauthenticated handshakes. */
class PeerAdmission(private val maxTotal: Int = 8, private val maxPending: Int = 4) {
    private var total = 0
    private var pending = 0
    init { require(maxTotal > 0 && maxPending in 1..maxTotal) }

    @Synchronized fun acquire(): Ticket? {
        if (total >= maxTotal || pending >= maxPending) return null
        total++; pending++
        return Ticket()
    }
    @Synchronized fun counts(): Pair<Int,Int> = total to pending

    inner class Ticket internal constructor(): AutoCloseable {
        private var closed = false
        private var isPending = true
        fun authenticated() = synchronized(this@PeerAdmission) {
            if (!closed && isPending) { pending--; isPending = false }
        }
        override fun close() = synchronized(this@PeerAdmission) {
            if (!closed) {
                closed = true
                total--
                if (isPending) { pending--; isPending = false }
            }
        }
    }
}
