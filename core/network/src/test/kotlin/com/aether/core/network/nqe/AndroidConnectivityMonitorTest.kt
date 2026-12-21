package com.aether.core.network.nqe

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.time.FakeClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
class AndroidConnectivityMonitorTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val nqe = NetworkQualityEstimator(FakeClock())
    private val monitor = AndroidConnectivityMonitor(cm, nqe)

    private fun caps(wifi: Boolean, validated: Boolean, kbps: Int): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also {
            val shadow = shadowOf(it)
            shadow.addTransportType(if (wifi) NetworkCapabilities.TRANSPORT_WIFI else NetworkCapabilities.TRANSPORT_CELLULAR)
            shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (validated) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (wifi) shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            shadow.setLinkDownstreamBandwidthKbps(kbps)
            shadow.setLinkUpstreamBandwidthKbps(kbps / 4)
        }

    @Test
    fun registersDefaultCallbackAndMapsCapabilities() {
        monitor.start()
        assertTrue(shadowOf(cm).networkCallbacks.contains(monitor.callback))

        val wifi = ShadowNetwork.newInstance(7)
        monitor.callback.onCapabilitiesChanged(wifi, caps(wifi = true, validated = true, kbps = 40_000))
        val snapshot = monitor.link.value
        assertEquals(LinkTransport.WIFI, snapshot.transport)
        assertTrue(snapshot.usable && snapshot.notMetered)
        assertEquals(40_000, snapshot.downstreamKbps)
        assertEquals(NetworkProfile.UNLIMITED_WIFI, nqe.profile.value)

        val cell = ShadowNetwork.newInstance(8)
        monitor.callback.onCapabilitiesChanged(cell, caps(wifi = false, validated = false, kbps = 100))
        assertFalse(monitor.link.value.usable)
        assertEquals(NetworkProfile.OFFLINE, nqe.profile.value)

        monitor.callback.onLost(cell)
        assertEquals(LinkSnapshot.NONE, monitor.link.value)
        monitor.stop()
        assertFalse(shadowOf(cm).networkCallbacks.contains(monitor.callback))
    }

    @Test
    fun temporarilyUnmeteredCellularCountsAsUnmetered() {
        monitor.start()
        val cell = ShadowNetwork.newInstance(9)
        monitor.callback.onCapabilitiesChanged(cell, caps(wifi = false, validated = true, kbps = 200_000))
        assertFalse("an ordinary cellular plan is metered", monitor.link.value.notMetered)
        val unlimited = caps(wifi = false, validated = true, kbps = 200_000).also {
            shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED)
        }
        monitor.callback.onCapabilitiesChanged(cell, unlimited)
        assertEquals(LinkTransport.CELLULAR, monitor.link.value.transport)
        assertTrue("an unlimited 5G plan is unmetered", monitor.link.value.notMetered)
        monitor.stop()
    }
}
