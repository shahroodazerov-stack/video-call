package com.aether.app

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import com.aether.app.navigation.AetherNavHost
import com.aether.app.navigation.DeepLinkRequest
import com.aether.app.platform.AppLock
import com.aether.app.platform.SavedMessages
import com.aether.app.platform.share.PendingShareStore
import com.aether.app.platform.share.SharedContent
import com.aether.app.startup.MemoryTrimCoordinator
import com.aether.app.ui.AppAccessibility
import com.aether.app.ui.AppLockScreen
import com.aether.app.ui.NotificationPermissionPrompt
import com.aether.app.ui.ProvideSafeUriHandler
import com.aether.core.common.id.Ulid
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherLinks
import com.aether.core.common.navigation.AetherNavigator
import com.aether.core.crypto.applock.AppLockState
import com.aether.core.crypto.secure.SecureWindowController
import com.aether.core.crypto.secure.SecureWindowHost
import com.aether.core.database.prefs.AccessibilityPreferencesRepository
import com.aether.core.database.prefs.NotificationPreferencesRepository
import com.aether.core.database.prefs.SecurityPreferencesRepository
import com.aether.core.database.prefs.StealthPreferencesRepository
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.input.IncognitoKeyboard
import com.aether.core.designsystem.spatial.ProvideSpatialLight
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherEcoMode
import com.aether.core.designsystem.theme.prefs.ThemePreferences
import com.aether.core.designsystem.theme.prefs.ThemePreferencesRepository
import com.aether.core.webrtc.notification.CallIntents
import com.aether.core.webrtc.notification.LockScreenCallWindow
import com.aether.feature.calls.navigation.callsGraph
import com.aether.feature.settings.security.PinReminderHost
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity :
    FragmentActivity(),
    SecureWindowHost {
    /** Sole owner of this window's FLAG_SECURE (per-chat, view-once, recovery key, Recents privacy). */
    @Inject
    override lateinit var secureWindow: SecureWindowController

    @Inject
    lateinit var themePreferences: ThemePreferencesRepository

    @Inject
    lateinit var securityPreferences: SecurityPreferencesRepository

    @Inject
    lateinit var accessibilityPreferences: AccessibilityPreferencesRepository

    @Inject
    lateinit var notificationPreferences: NotificationPreferencesRepository

    @Inject
    lateinit var stealthPreferences: StealthPreferencesRepository

    @Inject
    lateinit var pendingShare: PendingShareStore

    @Inject
    lateinit var savedMessages: SavedMessages

    @Inject
    lateinit var appLock: AppLock

    /**
     * The person's own theme, null until it is read; the splash stays until then, so the default palette never flashes.
     * The splash must wait for this value and not for a composition: while it holds the first draw the main thread is
     * never idle, and a Compose test only starts composing once the launch has gone idle.
     */
    private val theme = MutableStateFlow<ThemePreferences?>(null)

    private val startup: StartupViewModel by viewModels()
    private val deepLink = MutableStateFlow<DeepLinkRequest?>(null)

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase)
        val persian = java.util.Locale.forLanguageTag("fa-IR")
        applyOverrideConfiguration(
            Configuration().apply {
                setLocale(persian)
                setLayoutDirection(persian)
            },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        splash.setKeepOnScreenCondition { startup.route.value == StartRoute.Pending || theme.value == null || appLock.state.value == null }
        if (savedInstanceState == null) handle(intent)
        // Recents-thumbnail privacy belongs to the app lock; without it, the legacy FLAG_SECURE fallback would block
        // every screenshot on API < 33.
        lifecycleScope.launch {
            securityPreferences.preferences.collect { secureWindow.setHideInRecents(it.appLock) }
        }
        secureWindow.apply(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                secureWindow.policy.collect { secureWindow.apply(this@MainActivity) }
            }
        }
        lifecycleScope.launch { themePreferences.preferences.collect { theme.value = it } }
        setContent {
            val current by theme.collectAsState()
            val stealth by stealthPreferences.preferences.collectAsStateWithLifecycle(
                initialValue = StealthPreferencesRepository.DEFAULT,
            )
            val ecoActive = remember(stealth) { MemoryTrimCoordinator.resolveEcoActive(this@MainActivity, stealth) }
            current?.let { preferences ->
                CompositionLocalProvider(
                    LocalAetherEcoMode provides ecoActive,
                    androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl,
                ) {
                    AetherTheme(preferences) {
                        AppAccessibility(accessibilityPreferences) {
                            ProvideSpatialLight {
                                ProvideSafeUriHandler { LockedContent() }
                            }
                        }
                    }
                }
            }
        }
    }

    /** The app, or the lock screen over it; the navigation state is kept while locked. */
    @Composable
    private fun LockedContent() {
        val lock by appLock.state.collectAsStateWithLifecycle()
        val link by deepLink.collectAsStateWithLifecycle()
        val saved = rememberSaveableStateHolder()
        val call = link?.destination as? AetherDestination.ActiveCall
        when {
            lock == null -> Unit
            lock != AppLockState.Locked -> saved.SaveableStateProvider("app") { AppContent() }
            // A call can be answered without unlocking; only the call screen is reachable.
            call != null -> LockedCall(call)
            else -> AppLockScreen(this, onUnlocked = appLock.engine::onAuthenticated)
        }
    }

    @Composable
    private fun LockedCall(call: AetherDestination.ActiveCall) {
        // Leaving the call returns to the lock screen; nothing else can be opened from here.
        val onlyBack = object : AetherNavigator {
            override fun navigate(destination: AetherDestination, popUpToHome: Boolean) = Unit

            override fun back() {
                deepLink.value = null
            }
        }
        NavHost(rememberNavController(), startDestination = call) { callsGraph(onlyBack) }
    }

    @Composable
    private fun AppContent() {
        val route by startup.route.collectAsStateWithLifecycle()
        val link by deepLink.collectAsStateWithLifecycle()
        val incognito by securityPreferences.incognitoKeyboard.collectAsStateWithLifecycle(initialValue = false)
        // Test tags double as UiAutomator resource ids, so the macrobenchmarks (phases 181-183) can find lists.
        IncognitoKeyboard(enabled = incognito) {
            Box(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                when (val current = route) {
                    StartRoute.Pending -> Unit
                    StartRoute.SecureStorageUnavailable -> SecureStorageUnavailable(onRetry = startup::retry)
                    is StartRoute.Graph -> {
                        AetherNavHost(current.start, link, onDeepLinkOpened = { deepLink.value = null }) { onHome ->
                            NotificationPermissionPrompt(onHome, notificationPreferences)
                        }
                        // The weekly two-step PIN check only makes sense once registered.
                        if (current.start == AetherDestination.Home) PinReminderHost()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        if (intent?.action in SHARE_ACTIONS) {
            val content = intent?.let { SharedContent.fromIntent(it, contentResolver::getType) } ?: return
            pendingShare.put(content)
        }
        if (isSavedMessagesLink(intent)) {
            lifecycleScope.launch {
                savedMessages.chatId()?.let { deepLink.value = DeepLinkRequest(AetherDestination.Chat(it.toString()), System.nanoTime()) }
            }
            return
        }
        val destination = destinationOf(intent) ?: return
        if (destination is AetherDestination.ActiveCall) LockScreenCallWindow.apply(this)
        deepLink.value = DeepLinkRequest(destination, System.nanoTime())
    }

    companion object {
        const val ACTION_OPEN_CHAT = "com.aether.action.OPEN_CHAT"
        const val EXTRA_CHAT_ID = "com.aether.extra.CHAT_ID"

        /** Quick Voice Note widget: records into [EXTRA_CHAT_ID], or asks for the chat first. */
        const val ACTION_QUICK_VOICE_NOTE = "com.aether.action.QUICK_VOICE_NOTE"

        private val CALL_ACTIONS = setOf(CallIntents.ACTION_SHOW_INCOMING, CallIntents.ACTION_ANSWER, CallIntents.ACTION_SHOW_ONGOING)
        private val SHARE_ACTIONS = setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)

        /**
         * Maps launcher, widget, share-sheet, notification, call and link intents onto typed destinations. Ids from
         * intents are validated as ULIDs; links go through [AetherLinks] (Saved Messages needs the database and is
         * resolved by the caller).
         */
        fun destinationOf(intent: Intent?): AetherDestination? = when (intent?.action) {
            in CALL_ACTIONS -> intent?.getStringExtra(CallIntents.EXTRA_CALL_ID)
                ?.let { AetherDestination.ActiveCall(it, answer = intent.action == CallIntents.ACTION_ANSWER) }
            CallIntents.ACTION_SHOW_HISTORY -> AetherDestination.CallHistory
            ACTION_OPEN_CHAT -> intent?.chatIdExtra()?.let { AetherDestination.Chat(it) }
            ACTION_QUICK_VOICE_NOTE -> intent?.chatIdExtra()?.let { AetherDestination.Chat(it, startVoiceNote = true) }
                ?: AetherDestination.ChatPicker(voiceNote = true)
            in SHARE_ACTIONS -> AetherDestination.ChatPicker(chatId = intent?.directShareChatId())
            Intent.ACTION_VIEW -> intent?.dataString?.let { AetherLinks.parse(it, BuildConfig.AETHER_RP_ID) }
                ?.let { (it as? AetherLinks.Target.Destination)?.destination }
            else -> null
        }

        /** `aether://saved` needs the database (Note to Self is created on first use), so it is resolved separately. */
        fun isSavedMessagesLink(intent: Intent?): Boolean = intent?.action == Intent.ACTION_VIEW &&
            intent.dataString?.let { AetherLinks.parse(it, BuildConfig.AETHER_RP_ID) } == AetherLinks.Target.SavedMessages

        private fun Intent.directShareChatId(): String? = getStringExtra(ShortcutManagerCompat.EXTRA_SHORTCUT_ID)?.ulidOrNull()

        private fun Intent.chatIdExtra(): String? = getStringExtra(EXTRA_CHAT_ID)?.ulidOrNull()

        private fun String.ulidOrNull(): String? = Ulid.parseOrNull(this)?.toString()
    }
}

@Composable
private fun SecureStorageUnavailable(onRetry: () -> Unit) {
    val colors = AetherTheme.colors
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.canvas)
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        AetherCeramicCard(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 420.dp),
            elevated = true,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    imageVector = AetherIcons.LockShield,
                    contentDescription = null,
                    tint = colors.specularHighlight,
                    modifier = Modifier.size(36.dp),
                )
                Text(
                    text = stringResource(R.string.secure_storage_unavailable_title),
                    style = AetherTheme.typography.headline,
                    color = colors.ink,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = stringResource(R.string.secure_storage_unavailable_body),
                    style = AetherTheme.typography.body,
                    color = colors.inkSecondary,
                    textAlign = TextAlign.Center,
                )
                AetherCrystalButton(
                    text = stringResource(R.string.secure_storage_retry),
                    onClick = onRetry,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
