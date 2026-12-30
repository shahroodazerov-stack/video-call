package com.aether.feature.chat.conversation.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.common.id.Ulid
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.sync.location.LiveLocationRepository
import com.aether.feature.chat.R
import com.aether.feature.chat.conversation.ConversationViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private val LiveShareGlassSpec = GlassSpec(
    blurRadius = 24.dp,
    highlightAlpha = 0.24f,
    hairlineWidth = 0.85.dp,
)

/** Our own live location share in the open chat, while it runs: when it ends, and a way to stop it now. */
@HiltViewModel
class LiveShareViewModel @Inject constructor(savedStateHandle: SavedStateHandle, private val locations: LiveLocationRepository) :
    ViewModel() {
    private val chatId = savedStateHandle.get<String>(ConversationViewModel.ARG_CHAT_ID)?.let(Ulid::parseOrNull)

    /** End of the running share, or null when this chat has none. */
    val until: StateFlow<Instant?> = (chatId?.let { id -> locations.observeShare(id).map { it?.until } } ?: flowOf(null))
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), null)

    fun stop() {
        val id = chatId ?: return
        viewModelScope.launch { locations.stopLive(id) }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}

@Composable
fun LiveShareRoute(viewModel: LiveShareViewModel = hiltViewModel()) {
    val until by viewModel.until.collectAsStateWithLifecycle()
    until?.let { LiveShareBar(it, onStop = viewModel::stop) }
}

@Composable
fun LiveShareBar(until: Instant, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(until.atZone(ZoneId.systemDefault()))
    AetherGlassSurface(
        modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).testTag("live-share-bar"),
        shape = RoundedCornerShape(20.dp),
        spec = LiveShareGlassSpec,
        shadowElevation = 6.dp,
    ) {
        Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.MyLocation, contentDescription = null, tint = colors.online)
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.chat_live_share_until, time),
                style = AetherTheme.typography.bodySmall,
                color = colors.ink,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onStop, modifier = Modifier.testTag("live-share-stop")) {
                Text(stringResource(R.string.chat_live_share_stop), color = colors.error)
            }
        }
    }
}
