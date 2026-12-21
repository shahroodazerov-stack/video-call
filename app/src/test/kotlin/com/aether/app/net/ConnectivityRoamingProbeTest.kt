@file:Suppress("DEPRECATION") // NetworkInfo is the Android 8.x roaming source the probe falls back to.

package com.aether.app.net

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConnectivityRoamingProbeTest {
    private val network = mockk<Network>()

    private fun connectivity(cellular: Boolean, notRoaming: Boolean, legacyRoaming: Boolean?): ConnectivityManager {
        val caps = mockk<NetworkCapabilities> {
            every { hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) } returns cellular
            every { hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) } returns notRoaming
        }
        val info = legacyRoaming?.let { roaming -> mockk<NetworkInfo> { every { isRoaming } returns roaming } }
        return mockk {
            every { activeNetwork } returns network
            every { getNetworkCapabilities(network) } returns caps
            every { getNetworkInfo(network) } returns info
        }
    }

    @Test
    fun `android 9 and later read the not-roaming capability`() {
        assertFalse(ConnectivityRoamingProbe(connectivity(true, notRoaming = true, legacyRoaming = true), 28).isRoaming())
        assertTrue(ConnectivityRoamingProbe(connectivity(true, notRoaming = false, legacyRoaming = false), 34).isRoaming())
    }

    @Test
    fun `android 8 home cellular is not roaming although the capability it does not know reads false`() {
        assertFalse(ConnectivityRoamingProbe(connectivity(true, notRoaming = false, legacyRoaming = false), 26).isRoaming())
        assertTrue(ConnectivityRoamingProbe(connectivity(true, notRoaming = false, legacyRoaming = true), 27).isRoaming())
        assertFalse(ConnectivityRoamingProbe(connectivity(true, notRoaming = false, legacyRoaming = null), 27).isRoaming())
    }

    @Test
    fun `wi-fi and no network are never roaming`() {
        assertFalse(ConnectivityRoamingProbe(connectivity(false, notRoaming = false, legacyRoaming = true), 34).isRoaming())
        assertFalse(ConnectivityRoamingProbe(connectivity(false, notRoaming = false, legacyRoaming = true), 26).isRoaming())
        val offline = mockk<ConnectivityManager> { every { activeNetwork } returns null }
        assertFalse(ConnectivityRoamingProbe(offline, 34).isRoaming())
    }
}
