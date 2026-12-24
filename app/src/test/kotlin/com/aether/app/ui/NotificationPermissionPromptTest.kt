package com.aether.app.ui

import android.Manifest
import android.app.Application
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import com.aether.app.platform.ComposeHostActivityRule
import com.aether.core.database.prefs.NotificationPreferences
import com.aether.core.database.prefs.NotificationPreferencesRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NotificationPermissionPromptTest {
    val compose = createComposeRule()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(ComposeHostActivityRule()).around(compose)

    private val stored = MutableStateFlow(NotificationPreferences())
    private val preferences = mockk<NotificationPreferencesRepository> {
        every { preferences } returns stored
        coEvery { setPermissionAsked() } answers {
            stored.value.copy(permissionAsked = true).also { stored.value = it }
        }
        coEvery { setFullScreenCallsAsked() } answers {
            stored.value.copy(fullScreenCallsAsked = true).also { stored.value = it }
        }
    }
    private val asked = mutableListOf<Any?>()
    private var onHome by mutableStateOf(false)

    private fun show() {
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                asked += input
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                NotificationPermissionPrompt(onHome, preferences)
            }
        }
        compose.waitForIdle()
    }

    private fun goHome(home: Boolean) {
        onHome = home
        compose.waitForIdle()
    }

    @Test
    fun asksOnceWhenTheChatListAppears() {
        show()
        assertTrue("not during sign-up", asked.isEmpty())
        goHome(true)
        assertEquals(listOf<Any?>(Manifest.permission.POST_NOTIFICATIONS), asked)
        goHome(false)
        goHome(true)
        assertEquals("only once", 1, asked.size)
    }

    @Test
    fun doesNotAskWhenAlreadyAllowed() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        show()
        goHome(true)
        assertTrue(asked.isEmpty())
    }
}
