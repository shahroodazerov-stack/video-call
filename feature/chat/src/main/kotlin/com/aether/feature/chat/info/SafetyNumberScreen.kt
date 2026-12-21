package com.aether.feature.chat.info

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.crypto.fingerprint.VerificationResult
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.scaffold.AetherScaffold
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.qr.QrCodeImage
import com.aether.core.media.qr.QrScanner
import com.aether.core.sync.chat.ChatRepository
import com.aether.core.sync.chat.SafetyNumberRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.copyText
import com.aether.feature.chat.sheets.SheetButton
import com.aether.feature.chat.ui.ChatTopBar
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Base64
import javax.inject.Inject
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@Immutable
data class SafetyNumberUiState(
    val name: String = "",
    /** 12 groups of 5 digits; empty while there is no session with the contact. */
    val groups: ImmutableList<String> = persistentListOf(),
    val isVerified: Boolean = false,
    val loaded: Boolean = false,
    /** Text form of this device's scannable code; null while there is no session with the contact. */
    val qrText: String? = null,
    val scanning: Boolean = false,
    val scanResult: ScanResult? = null,
)

/** What scanning the contact's code concluded. */
enum class ScanResult { VERIFIED, MISMATCH, NOT_A_SAFETY_NUMBER }

/** Text form of the binary safety-number payload: a fixed prefix (so unrelated QR codes are ignored) + URL-safe Base64. */
object SafetyNumberQr {
    private const val PREFIX = "aether-sn:"

    fun encode(payload: ByteArray): String = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(payload)

    /** The payload, or null when [text] is not an Aether safety-number code. */
    fun decode(text: String): ByteArray? {
        if (!text.startsWith(PREFIX)) return null
        return try {
            Base64.getUrlDecoder().decode(text.substring(PREFIX.length))
        } catch (expected: IllegalArgumentException) {
            null
        }
    }
}

/** Phase 098 — safety-number card: compare the 60 digits out of band and mark the contact verified. */
@HiltViewModel
class SafetyNumberViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    chats: ChatRepository,
    private val safety: SafetyNumberRepository,
) : ViewModel() {
    private val userId: String = requireNotNull(savedStateHandle.get<String>(ContactInfoViewModel.ARG_USER_ID))
    private val number = MutableStateFlow<Loaded?>(null)
    private val scan = MutableStateFlow(ScanState())

    init {
        viewModelScope.launch {
            val n = safety.safetyNumber(userId)
            number.value = Loaded(n?.displayGroups.orEmpty().toImmutableList(), n?.let { SafetyNumberQr.encode(it.qrPayload()) })
        }
    }

    val state: StateFlow<SafetyNumberUiState> = combine(chats.observeUser(userId), number, scan) { user, n, s ->
        SafetyNumberUiState(
            name = user?.displayName ?: userId,
            groups = n?.groups ?: persistentListOf(),
            isVerified = user?.identityVerified == true,
            loaded = n != null,
            qrText = n?.qrText,
            scanning = s.scanning,
            scanResult = s.result,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), SafetyNumberUiState())

    fun setVerified(verified: Boolean) {
        viewModelScope.launch { safety.setVerified(userId, verified) }
    }

    fun setScanning(scanning: Boolean) {
        scan.value = ScanState(scanning = scanning, result = if (scanning) null else scan.value.result)
    }

    /** Scanner callback: ignores codes that are not safety numbers (keeps scanning), verifies the rest. */
    fun onScanned(text: String): Boolean {
        val payload = SafetyNumberQr.decode(text) ?: return false
        scan.value = ScanState(scanning = false)
        viewModelScope.launch {
            val result = when (safety.verifyScanned(userId, payload)) {
                VerificationResult.VERIFIED -> ScanResult.VERIFIED
                VerificationResult.MISMATCH -> ScanResult.MISMATCH
                VerificationResult.NOT_A_SAFETY_NUMBER -> ScanResult.NOT_A_SAFETY_NUMBER
            }
            scan.value = ScanState(result = result)
        }
        return true
    }

    private data class Loaded(val groups: ImmutableList<String>, val qrText: String?)

    private data class ScanState(val scanning: Boolean = false, val result: ScanResult? = null)

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

@Composable
fun SafetyNumberRoute(onBack: () -> Unit, viewModel: SafetyNumberViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.setScanning(true)
    }
    SafetyNumberScreen(
        state = state,
        onSetVerified = viewModel::setVerified,
        onBack = onBack,
        onScan = {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            if (granted) viewModel.setScanning(true) else camera.launch(Manifest.permission.CAMERA)
        },
        onCloseScanner = { viewModel.setScanning(false) },
        scanner = { modifier -> QrScanner(onScanned = viewModel::onScanned, modifier = modifier) },
    )
}

@Composable
fun SafetyNumberScreen(
    state: SafetyNumberUiState,
    onSetVerified: (Boolean) -> Unit,
    onBack: () -> Unit,
    onScan: () -> Unit = {},
    onCloseScanner: () -> Unit = {},
    scanner: @Composable (Modifier) -> Unit = {},
) {
    val colors = AetherTheme.colors
    val clipboard = LocalClipboard.current
    val clipScope = rememberCoroutineScope()
    AetherScaffold(
        modifier = Modifier.testTag("safety-number"),
        topBar = { ChatTopBar(stringResource(R.string.chat_safety_title), onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding(),
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.chat_safety_explainer, state.name),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
            if (state.loaded && state.groups.isEmpty()) {
                Text(
                    stringResource(R.string.chat_safety_unavailable),
                    style = AetherTheme.typography.body,
                    color = colors.ink,
                    modifier = Modifier.padding(20.dp),
                )
                return@Column
            }
            state.qrText?.let { SafetyQrCard(it, state.name) }
            AetherGlassSurface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(22.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp).testTag("safety-digits"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.groups.chunked(GROUPS_PER_ROW).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            row.forEach { Text(it, style = AetherTheme.typography.safetyNumber, color = colors.ink) }
                        }
                    }
                    IconButton(onClick = { clipScope.launch { clipboard.copyText(state.groups.joinToString(" ")) } }) {
                        Icon(
                            Icons.Rounded.ContentCopy,
                            contentDescription = stringResource(R.string.chat_safety_copy),
                            tint = colors.inkSecondary,
                        )
                    }
                }
            }
            SheetButton(
                stringResource(if (state.isVerified) R.string.chat_safety_clear_verified else R.string.chat_safety_mark_verified),
                enabled = state.groups.isNotEmpty(),
                onClick = { onSetVerified(!state.isVerified) },
                modifier = Modifier.testTag("safety-toggle"),
            )
            ScanSection(state, onScan, onCloseScanner, scanner)
        }
    }
}

@Composable
private fun SafetyQrCard(text: String, name: String) {
    val colors = AetherTheme.colors
    AetherGlassSurface(Modifier.fillMaxWidth().padding(horizontal = 16.dp), shape = RoundedCornerShape(22.dp)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            QrCodeImage(
                text = text,
                dark = Color.Black,
                light = Color.White,
                contentDescription = stringResource(R.string.chat_safety_qr, name),
                modifier = Modifier.size(QR_SIZE).clip(RoundedCornerShape(16.dp)).testTag("safety-qr"),
            )
            Text(
                stringResource(R.string.chat_safety_qr_hint, name),
                style = AetherTheme.typography.bodySmall,
                color = colors.inkSecondary,
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

@Composable
private fun ScanSection(
    state: SafetyNumberUiState,
    onScan: () -> Unit,
    onCloseScanner: () -> Unit,
    scanner: @Composable (Modifier) -> Unit,
) {
    val colors = AetherTheme.colors
    if (state.scanning) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(QR_SIZE + 60.dp).clip(RoundedCornerShape(22.dp))) {
            scanner(Modifier.fillMaxSize().testTag("safety-scanner"))
        }
        SheetButton(
            stringResource(R.string.chat_safety_scan_cancel),
            enabled = true,
            onClick = onCloseScanner,
            modifier = Modifier.testTag("safety-scan-cancel"),
        )
        return
    }
    if (state.qrText != null) {
        SheetButton(stringResource(R.string.chat_safety_scan), enabled = true, onClick = onScan, modifier = Modifier.testTag("safety-scan"))
    }
    state.scanResult?.let { result ->
        val message = when (result) {
            ScanResult.VERIFIED -> stringResource(R.string.chat_safety_scan_verified, state.name)
            ScanResult.MISMATCH -> stringResource(R.string.chat_safety_scan_mismatch, state.name)
            ScanResult.NOT_A_SAFETY_NUMBER -> stringResource(R.string.chat_safety_scan_invalid)
        }
        Text(
            message,
            style = AetherTheme.typography.body,
            color = if (result == ScanResult.VERIFIED) colors.ink else colors.error,
            modifier = Modifier.padding(horizontal = 20.dp).testTag("safety-scan-result"),
        )
    }
}

private val QR_SIZE = 220.dp

private const val GROUPS_PER_ROW = 4
