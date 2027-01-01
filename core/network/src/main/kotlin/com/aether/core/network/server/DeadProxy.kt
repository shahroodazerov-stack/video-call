package com.aether.core.network.server

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * The safety net under maximum privacy: installed as the process's proxy selector, it sends everything that asks
 * Java for a route (URL connections, media players, HTTP clients nobody configured) to a port where nothing
 * listens. Plain sockets and native code do not ask, and are stopped where they start.
 */
object DeadProxy : ProxySelector() {
    private const val DISCARD_PORT = 9
    private val nowhere = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("127.0.0.1", DISCARD_PORT)))

    override fun select(uri: URI?): List<Proxy> = nowhere

    override fun connectFailed(uri: URI?, address: SocketAddress?, failure: IOException?) = Unit
}
