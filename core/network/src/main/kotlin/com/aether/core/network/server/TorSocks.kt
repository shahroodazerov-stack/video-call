package com.aether.core.network.server

/** The Tor client on this phone, started the first time it is asked for. */
fun interface TorSocks {
    /** Its SOCKS port on the loopback address, or null if it is not ready within [waitMillis]. Blocks. */
    fun port(waitMillis: Long): Int?
}
