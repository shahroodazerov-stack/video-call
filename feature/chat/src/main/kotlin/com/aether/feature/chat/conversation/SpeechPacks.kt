package com.aether.feature.chat.conversation

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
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
    Column {
        TextButton(onClick = { vm.estimator.preferText(!preferText) }) {
            Text(stringResource(if (preferText) R.string.automatic_data else R.string.prefer_text))
        }
        Text(stringResource(R.string.pack_instructions))
        vm.models.models.filter { it.language in setOf("en", "fa") }.forEach { model ->
            val state = states[model.id]
            val installed = state == ModelInstallState.Installed
            val label = if (model.language == "fa") "فارسی" else "English"
            val size = Formatter.formatShortFileSize(context, model.archiveBytes)
            TextButton(
                onClick = { vm.change(model, installed) },
                enabled = (installed || !preferText) && state !is ModelInstallState.Downloading && state != ModelInstallState.Installing,
            ) {
                Text(stringResource(if (installed) R.string.pack_remove else R.string.pack_add, label, size))
            }
            if (state is ModelInstallState.Failed) Text(stringResource(R.string.pack_failed))
        }
    }
}
