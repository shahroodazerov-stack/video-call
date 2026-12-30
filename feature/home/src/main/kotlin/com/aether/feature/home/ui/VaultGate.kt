package com.aether.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.glass.GlassSpec
import com.aether.core.designsystem.glass.LocalAetherHazeState
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.VaultUi
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.collections.immutable.ImmutableList

/**
 * The Vault tab's smoked optical-crystal PIN gate. The same screen answers the real PIN, a decoy PIN and a wrong
 * PIN; only the rows that appear afterwards differ. The entered PIN is cleared after every attempt and never saved
 * across process death.
 */
@Composable
internal fun VaultGate(vault: VaultUi, onSubmit: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    val creating = vault == VaultUi.NotConfigured
    val locked = vault as? VaultUi.Locked
    var pin by remember { mutableStateOf("") }
    val canSubmit = pin.length >= MIN_PIN && locked?.busy != true
    val submit = {
        if (canSubmit) {
            onSubmit(pin)
            pin = ""
        }
    }
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag(HomeTestTags.VAULT_GATE),
        shape = VaultCardShape,
        tint = colors.surfaceGlass,
        spec = VaultGlassSpec,
        shadowElevation = 14.dp,
        border = colors.hairline,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp, vertical = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            AetherGlassSurface(
                modifier = Modifier.size(64.dp),
                shape = CircleShape,
                tint = colors.surfaceElevated.copy(alpha = 0.85f),
                border = colors.specularHighlight.copy(alpha = VAULT_MEDALLION_RIM_ALPHA),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = AetherIcons.vector(AetherIcon.LockShield),
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(30.dp),
                    )
                }
            }
            Text(
                text = stringResource(if (creating) R.string.home_vault_create_title else R.string.home_vault_locked_title),
                style = AetherTheme.typography.title,
                color = homeTitleColor(colors),
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(if (creating) R.string.home_vault_create_body else R.string.home_vault_locked_body),
                style = AetherTheme.typography.body,
                color = colors.inkSecondary,
                textAlign = TextAlign.Center,
            )
            CaptionTextField(
                value = pin,
                onValueChange = { next -> pin = next.filter(Char::isDigit).take(MAX_PIN) },
                label = stringResource(R.string.home_vault_pin),
                tag = HomeTestTags.VAULT_PIN,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth(),
            )
            if (locked?.error == true) {
                Text(
                    text = if (locked.retryAfterSeconds > 0) {
                        stringResource(R.string.home_vault_retry, locked.retryAfterSeconds)
                    } else {
                        stringResource(R.string.home_vault_wrong_pin)
                    },
                    style = AetherTheme.typography.bodySmall,
                    color = colors.error,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(HomeTestTags.VAULT_ERROR),
                )
            }
            AetherCrystalButton(
                text = stringResource(if (creating) R.string.home_vault_create else R.string.home_vault_unlock),
                onClick = submit,
                enabled = canSubmit,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .testTag(HomeTestTags.VAULT_UNLOCK),
            )
        }
    }
}

/** Shown above an open vault's rows: lock it again, or hide more chats in it. */
@Composable
internal fun VaultOpenBar(onLock: () -> Unit, onAdd: () -> Unit, modifier: Modifier = Modifier) {
    val colors = AetherTheme.colors
    AetherGlassSurface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        shape = RoundedCornerShape(20.dp),
        tint = colors.surfaceGlass,
        spec = VaultBarGlassSpec,
        border = colors.hairline,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onLock, modifier = Modifier.testTag(HomeTestTags.VAULT_LOCK)) {
                Icon(
                    imageVector = AetherIcons.vector(AetherIcon.LockShield),
                    contentDescription = null,
                    tint = orbIconTint(colors),
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.home_vault_lock),
                    style = AetherTheme.typography.label,
                    color = colors.ink,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
            TextButton(onClick = onAdd, modifier = Modifier.testTag(HomeTestTags.VAULT_ADD)) {
                Text(
                    text = stringResource(R.string.home_vault_add),
                    style = AetherTheme.typography.label,
                    color = colors.accent,
                )
            }
        }
    }
}

/** Multi-select smoked optical-crystal dialog of regular chats to hide in the open vault. */
@Composable
internal fun VaultPicker(candidates: ImmutableList<ChatRowUi>, onMove: (List<String>) -> Unit, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    val eco = AetherTheme.ecoMode
    val hazeState = if (eco) null else LocalAetherHazeState.current
    var chosen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val stackButtons = LocalDensity.current.fontScale > VAULT_STACK_FONT_SCALE
    BackHandler(onBack = onDismiss)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (hazeState != null) {
                    Modifier.hazeEffect(hazeState, HazeStyle(colors.canvas, HazeTint(colors.scrim), 18.dp, 0f))
                } else {
                    Modifier
                },
            )
            .background(colors.scrim),
        contentAlignment = Alignment.Center,
    ) {
        AetherGlassSurface(
            modifier = Modifier
                .padding(20.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .testTag(HomeTestTags.VAULT_PICKER),
            shape = VaultCardShape,
            tint = colors.surfaceGlass,
            spec = VaultGlassSpec,
            shadowElevation = 18.dp,
            border = colors.hairline,
        ) {
            Column(Modifier.padding(vertical = 18.dp)) {
                Text(
                    text = stringResource(R.string.home_vault_add_title),
                    style = AetherTheme.typography.title,
                    color = homeTitleColor(colors),
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
                Text(
                    text = stringResource(R.string.home_vault_add_body),
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(candidates, key = { it.id }) { row ->
                        val selected = row.id in chosen
                        VaultCandidateRow(
                            row = row,
                            selected = selected,
                            onToggle = { on -> chosen = if (on) chosen + row.id else chosen - row.id },
                        )
                    }
                }
                if (candidates.isEmpty()) {
                    Text(
                        text = stringResource(R.string.home_vault_add_none),
                        style = AetherTheme.typography.body,
                        color = colors.inkSecondary,
                        modifier = Modifier.padding(20.dp),
                    )
                }
                VaultPickerActions(
                    selectedCount = chosen.size,
                    stackButtons = stackButtons,
                    onMove = { onMove(chosen) },
                    onDismiss = onDismiss,
                )
            }
        }
    }
}

@Composable
private fun VaultCandidateRow(row: ChatRowUi, selected: Boolean, onToggle: (Boolean) -> Unit) {
    val colors = AetherTheme.colors
    AetherCeramicCard(
        shape = RoundedCornerShape(16.dp),
        elevated = selected,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = selected, role = Role.Checkbox, onValueChange = onToggle)
            .testTag(HomeTestTags.vaultCandidate(row.id)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AetherAvatar(row.avatar, size = 38.dp, contentDescription = null)
            Text(
                text = row.title,
                style = AetherTheme.typography.body,
                color = colors.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Checkbox(
                checked = selected,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(
                    checkedColor = colors.accent,
                    uncheckedColor = colors.inkSecondary,
                    checkmarkColor = colors.onAccent,
                ),
            )
        }
    }
}

@Composable
private fun VaultPickerActions(
    selectedCount: Int,
    stackButtons: Boolean,
    onMove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val padding = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp)
    if (stackButtons) {
        Column(padding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            AetherCrystalButton(
                text = stringResource(R.string.home_vault_move, selectedCount),
                onClick = onMove,
                enabled = selectedCount > 0,
                modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.VAULT_MOVE),
            )
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.home_vault_cancel),
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        Row(padding, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.home_vault_cancel),
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            )
            AetherCrystalButton(
                text = stringResource(R.string.home_vault_move, selectedCount),
                onClick = onMove,
                enabled = selectedCount > 0,
                modifier = Modifier.weight(1f).testTag(HomeTestTags.VAULT_MOVE),
            )
        }
    }
}

private const val MIN_PIN = 4
private const val MAX_PIN = 12
private const val VAULT_MEDALLION_RIM_ALPHA = 0.34f
private const val VAULT_STACK_FONT_SCALE = 1.35f
private val VaultCardShape = RoundedCornerShape(28.dp)

private val VaultGlassSpec = GlassSpec(
    blurRadius = 30.dp,
    noiseAlpha = 0.045f,
    highlightAlpha = 0.28f,
    hairlineWidth = 0.85.dp,
)

private val VaultBarGlassSpec = GlassSpec(
    blurRadius = 22.dp,
    noiseAlpha = 0.035f,
    highlightAlpha = 0.22f,
    hairlineWidth = 0.75.dp,
)
