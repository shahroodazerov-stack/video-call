package com.aether.feature.chat.ui

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.aether.core.designsystem.controls.AetherHeader
import com.aether.core.designsystem.controls.EmptyState
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image

/** The large, touchable title of the secondary chat screens (thread, forward, starred, scheduled, info). */
@Composable
fun ChatTopBar(title: String, onBack: () -> Unit, modifier: Modifier = Modifier, actions: @Composable RowScope.() -> Unit = {}) =
    AetherHeader(title, modifier, onBack = onBack, actions = actions)

/** What a list says while it has nothing to show. */
@Composable
fun EmptyNote(text: String, modifier: Modifier = Modifier, icon: AetherIcon = AetherIcon.Chats) = EmptyState(icon.image, text, modifier)
