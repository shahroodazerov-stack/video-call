package com.aether.app.startup

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.firebase.FirebaseApp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PushSetupTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val settings = FirebaseSettings("project", "1:1234567890:android:abcdef", "key", "1234567890")

    @After
    fun tearDown() = FirebaseApp.getApps(context).forEach { it.delete() }

    @Test
    fun aBuildWithoutAProjectLeavesFirebaseAlone() {
        assertFalse(PushSetup.initialize(context, settings.copy(apiKey = "")))
        assertTrue(FirebaseApp.getApps(context).isEmpty())
    }

    @Test
    fun aConfiguredBuildIsReadyForPushes() {
        assertTrue(PushSetup.initialize(context, settings))
        assertTrue("again in the same process", PushSetup.initialize(context, settings))
        assertEquals("1234567890", FirebaseApp.getInstance().options.gcmSenderId)
        assertEquals("project", FirebaseApp.getInstance().options.projectId)
    }
}
