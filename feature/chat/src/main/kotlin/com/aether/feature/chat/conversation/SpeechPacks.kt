package com.aether.feature.chat.conversation

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.media.transcription.ModelInstallState
import com.aether.core.media.transcription.TranscriptionModel
import com.aether.core.media.transcription.TranscriptionModelManager
import com.aether.core.network.nqe.NetworkQualityEstimator
import com.aether.feature.chat.R
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import javax.inject.Inject
import kotlinx.coroutines.launch

@HiltViewModel
class SpeechPackViewModel @Inject constructor(
    val models: TranscriptionModelManager,
    val estimator: NetworkQualityEstimator,
) : ViewModel() {
    fun change(model: TranscriptionModel, installed: Boolean) {
        viewModelScope.launch {
            try {
                if (installed) models.uninstall(model) else models.install(model)
            } catch (_: IOException) {
                // The manager publishes the failed state and deletes incomplete downloads.
            }
        }
    }
}

@Composable
internal fun SpeechPacks(vm: SpeechPackViewModel = hiltViewModel()) {
    val states by vm.models.states.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val preferText by vm.estimator.preferText.collectAsStateWithLifecycle()
    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        AetherTextButton(onClick = { vm.estimator.preferText(!preferText) }) {
            Text(stringResource(if (preferText) R.string.automatic_data else R.string.prefer_text))
        }
        PanelText(stringResource(R.string.pack_instructions))
        vm.models.models.filter { it.language in setOf("en", "fa") }.forEach { model ->
            val state = states[model.id]
            val installed = state == ModelInstallState.Installed
            val label = if (model.language == "fa") "فارسی" else "English"
            val size = Formatter.formatShortFileSize(context, model.archiveBytes)
            AetherTextButton(
                onClick = { vm.change(model, installed) },
                enabled = (installed || !preferText) && state !is ModelInstallState.Downloading && state != ModelInstallState.Installing,
            ) {
                Text(stringResource(if (installed) R.string.pack_remove else R.string.pack_add, label, size))
            }
            if (state is ModelInstallState.Failed) PanelText(stringResource(R.string.pack_failed))
        }
    }
}
