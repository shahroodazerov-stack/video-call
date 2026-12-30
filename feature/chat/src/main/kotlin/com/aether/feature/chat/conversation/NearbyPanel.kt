package com.aether.feature.chat.conversation

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.common.id.Ulid
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.mesh.MeshMessenger
import com.aether.core.sync.mesh.MeshSendResult
import com.aether.core.sync.mesh.MeshTransport
import com.aether.core.sync.mesh.NearbyMeshTransport
import com.aether.core.sync.outbox.OutboxProcessor
import com.aether.feature.chat.R
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@HiltViewModel
class NearbyViewModel @Inject constructor(
    transport: MeshTransport,
    val mesh: MeshMessenger,
    private val outbox: OutboxProcessor,
) : ViewModel() {
    val radio = transport as NearbyMeshTransport

    suspend fun listen(peer: String) = coroutineScope {
        val listener = mesh.start(this, peer)
        try {
            radio.start()
            delay(120_000)
        } finally {
            withContext(NonCancellable) { radio.stop() }
            listener.cancel()
        }
    }

    suspend fun offer(chat: String, peer: String): Boolean = withTimeoutOrNull(15_000) {
        outbox.offerLocal(Ulid.parse(chat), peer) { mesh.send(it) is MeshSendResult.Queued }
    } == true
}

private fun permissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) {
        add(Manifest.permission.BLUETOOTH_ADVERTISE)
        add(Manifest.permission.BLUETOOTH_CONNECT)
        add(Manifest.permission.BLUETOOTH_SCAN)
    }
    if (Build.VERSION.SDK_INT >= 33) {
        add(Manifest.permission.NEARBY_WIFI_DEVICES)
    } else {
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}.toTypedArray()

@Composable
internal fun NearbyPanel(chat: String, peer: String, title: String, vm: NearbyViewModel = hiltViewModel()) {
    var active by remember(chat) { mutableStateOf(false) }
    var result by remember(chat) { mutableStateOf<Int?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        active = permissions().all { grants[it] == true }
        if (!active) result = R.string.nearby_failed
    }
    LaunchedEffect(active, chat) {
        if (active) {
            try {
                vm.listen(peer)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                result = R.string.nearby_failed
            } finally {
                active = false
            }
        }
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PanelText(stringResource(R.string.nearby_info, title))
        AetherTextButton(onClick = { if (active) active = false else permission.launch(permissions()) }) {
            Text(stringResource(if (active) R.string.nearby_stop else R.string.nearby_start))
        }
        if (active) NearbyActions(vm, chat, peer) { result = it }
        result?.let { Text(stringResource(it)) }
    }
}

@Composable
private fun NearbyActions(vm: NearbyViewModel, chat: String, peer: String, report: (Int) -> Unit) {
    val requests by vm.radio.pairingRequests.collectAsStateWithLifecycle()
    val peers by vm.mesh.peers.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    requests.forEach { (endpoint, code) ->
        AetherTextButton(onClick = { vm.radio.decide(endpoint, code, true) }) {
            Text(stringResource(R.string.nearby_confirm, code))
        }
        AetherTextButton(onClick = { vm.radio.decide(endpoint, code, false) }) { Text(stringResource(R.string.nearby_reject)) }
    }
    if (peers.values.any { it.user.toString() == peer }) {
        AetherTextButton(
            enabled = !busy,
            onClick = {
                busy = true
                scope.launch {
                    try {
                        report(if (vm.offer(chat, peer)) R.string.nearby_queued else R.string.nearby_failed)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        report(R.string.nearby_failed)
                    } finally {
                        busy = false
                    }
                }
            },
        ) { Text(stringResource(R.string.nearby_offer)) }
    }
}

/** Plain words on a panel, in the quiet ink. */
@Composable
internal fun PanelText(text: String, modifier: Modifier = Modifier) {
    Text(text, style = AetherTheme.typography.bodySmall, color = AetherTheme.colors.inkSecondary, modifier = modifier)
}
