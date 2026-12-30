package com.aether.core.media.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import com.aether.core.designsystem.controls.AetherChip

/** A word to press. An action such as "Done" may look chosen without being a selected option; [choice] says which it is. */
@Composable
internal fun MediaChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    choice: Boolean = false,
    onClick: () -> Unit,
) {
    AetherChip(label, selected, onClick, modifier, enabled = enabled, role = if (choice) Role.RadioButton else Role.Button)
}
