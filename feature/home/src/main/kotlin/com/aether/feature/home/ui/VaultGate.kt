package com.aether.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.controls.AetherButton
import com.aether.core.designsystem.controls.AetherQuietButton
import com.aether.core.designsystem.controls.AetherRow
import com.aether.core.designsystem.controls.AetherTextButton
import com.aether.core.designsystem.controls.AetherTextField
import com.aether.core.designsystem.controls.AetherTray
import com.aether.core.designsystem.controls.PlayBubble
import com.aether.core.designsystem.controls.SelectionBead
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.image
import com.aether.core.designsystem.matter.MatterShape
import com.aether.core.designsystem.matter.riseIn
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.VaultUi
import kotlinx.collections.immutable.ImmutableList

/**
 * The Vault asks for its PIN. The same screen answers the real PIN, a decoy PIN and a wrong PIN; only the rows that
 * appear afterwards differ. The entered PIN is cleared after every attempt and never saved across process death.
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
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 28.dp, vertical = 20.dp)
            .testTag(HomeTestTags.VAULT_GATE),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PlayBubble(138.dp, Modifier.padding(bottom = 6.dp), seed = 4.4f) {
            Icon(AetherIcon.Lock.image, contentDescription = null, tint = colors.ink, modifier = Modifier.size(40.dp))
        }
        Text(
            text = stringResource(if (creating) R.string.home_vault_create_title else R.string.home_vault_locked_title),
            style = AetherTheme.typography.title,
            color = colors.ink,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(if (creating) R.string.home_vault_create_body else R.string.home_vault_locked_body),
            style = AetherTheme.typography.body,
            color = colors.inkSecondary,
            textAlign = TextAlign.Center,
        )
        AetherTextField(
            value = pin,
            onValueChange = { next -> pin = next.filter(Char::isDigit).take(MAX_PIN) },
            placeholder = stringResource(R.string.home_vault_pin),
            isError = locked?.error == true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.VAULT_PIN),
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
        AetherButton(
            text = stringResource(if (creating) R.string.home_vault_create else R.string.home_vault_unlock),
            onClick = submit,
            enabled = canSubmit,
            modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.VAULT_UNLOCK),
        )
    }
}

/** Above an open vault's rows: lock it again, or hide more chats in it. */
@Composable
internal fun VaultOpenBar(onLock: () -> Unit, onAdd: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AetherTextButton(onClick = onLock, modifier = Modifier.testTag(HomeTestTags.VAULT_LOCK)) {
            Icon(AetherIcon.Lock.image, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.home_vault_lock))
        }
        AetherTextButton(onClick = onAdd, modifier = Modifier.testTag(HomeTestTags.VAULT_ADD)) {
            Icon(AetherIcon.Add.image, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.home_vault_add))
        }
    }
}

/** Choose the chats to hide in the open vault. */
@Composable
internal fun VaultPicker(candidates: ImmutableList<ChatRowUi>, onMove: (List<String>) -> Unit, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    var chosen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { } }, contentAlignment = Alignment.Center) {
        AetherTray(
            modifier = Modifier
                .padding(18.dp)
                .widthIn(max = 480.dp)
                .fillMaxWidth()
                .riseIn()
                .testTag(HomeTestTags.VAULT_PICKER),
            shape = MatterShape.Sheet,
            matter = AetherTheme.matter.raised,
        ) {
            Column(Modifier.padding(vertical = 22.dp)) {
                Text(
                    text = stringResource(R.string.home_vault_add_title),
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
                Text(
                    text = stringResource(R.string.home_vault_add_body),
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                )
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 360.dp)) {
                    items(candidates, key = { it.id }) { row ->
                        val selected = row.id in chosen
                        AetherRow(
                            title = row.title,
                            checked = selected,
                            onClick = { chosen = if (selected) chosen - row.id else chosen + row.id },
                            modifier = Modifier.testTag(HomeTestTags.vaultCandidate(row.id)),
                            leading = { AetherAvatar(row.avatar, size = 44.dp, contentDescription = null) },
                            trailing = { SelectionBead(selected) },
                        )
                    }
                }
                if (candidates.isEmpty()) {
                    Text(
                        text = stringResource(R.string.home_vault_add_none),
                        style = AetherTheme.typography.body,
                        color = colors.inkSecondary,
                        modifier = Modifier.padding(24.dp),
                    )
                }
                Column(
                    Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AetherButton(
                        text = stringResource(R.string.home_vault_move, chosen.size),
                        onClick = { onMove(chosen) },
                        enabled = chosen.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.VAULT_MOVE),
                    )
                    AetherQuietButton(stringResource(R.string.home_vault_cancel), onDismiss, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

private const val MIN_PIN = 4
private const val MAX_PIN = 12
