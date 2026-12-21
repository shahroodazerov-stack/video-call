package com.aether.feature.home.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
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
import com.aether.core.designsystem.icon.AetherIcon
import com.aether.core.designsystem.icon.AetherIcons
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.feature.home.R
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.VaultUi
import kotlinx.collections.immutable.ImmutableList

/**
 * The Vault tab's PIN gate. The same screen answers the real PIN, a decoy PIN and a wrong PIN; only the rows that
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
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 24.dp).testTag(HomeTestTags.VAULT_GATE),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(AetherIcons.vector(AetherIcon.LockShield), contentDescription = null, tint = colors.accent, modifier = Modifier.size(48.dp))
        Text(
            stringResource(if (creating) R.string.home_vault_create_title else R.string.home_vault_locked_title),
            style = AetherTheme.typography.title,
            color = colors.ink,
        )
        Text(
            stringResource(if (creating) R.string.home_vault_create_body else R.string.home_vault_locked_body),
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
                if (locked.retryAfterSeconds > 0) {
                    stringResource(R.string.home_vault_retry, locked.retryAfterSeconds)
                } else {
                    stringResource(R.string.home_vault_wrong_pin)
                },
                style = AetherTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(HomeTestTags.VAULT_ERROR),
            )
        }
        Button(onClick = submit, enabled = canSubmit, modifier = Modifier.fillMaxWidth().testTag(HomeTestTags.VAULT_UNLOCK)) {
            Text(stringResource(if (creating) R.string.home_vault_create else R.string.home_vault_unlock))
        }
    }
}

/** Shown above an open vault's rows: lock it again, or hide more chats in it. */
@Composable
internal fun VaultOpenBar(onLock: () -> Unit, onAdd: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = onLock, modifier = Modifier.testTag(HomeTestTags.VAULT_LOCK)) {
            Icon(AetherIcons.vector(AetherIcon.LockShield), contentDescription = null, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.home_vault_lock), modifier = Modifier.padding(start = 8.dp))
        }
        TextButton(onClick = onAdd, modifier = Modifier.testTag(HomeTestTags.VAULT_ADD)) {
            Text(stringResource(R.string.home_vault_add))
        }
    }
}

/** Multi-select list of regular chats to hide in the open vault. */
@Composable
internal fun VaultPicker(candidates: ImmutableList<ChatRowUi>, onMove: (List<String>) -> Unit, onDismiss: () -> Unit) {
    val colors = AetherTheme.colors
    var chosen by rememberSaveable { mutableStateOf(emptyList<String>()) }
    BackHandler(onBack = onDismiss)
    Box(Modifier.fillMaxSize().background(colors.scrim), contentAlignment = Alignment.Center) {
        Surface(
            modifier = Modifier.padding(24.dp).widthIn(max = 480.dp).fillMaxWidth().testTag(HomeTestTags.VAULT_PICKER),
            shape = RoundedCornerShape(28.dp),
            color = colors.surfaceElevated,
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.padding(vertical = 16.dp)) {
                Text(
                    stringResource(R.string.home_vault_add_title),
                    style = AetherTheme.typography.title,
                    color = colors.ink,
                    modifier = Modifier.padding(horizontal = 20.dp),
                )
                Text(
                    stringResource(R.string.home_vault_add_body),
                    style = AetherTheme.typography.bodySmall,
                    color = colors.inkSecondary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(candidates, key = { it.id }) { row ->
                        val selected = row.id in chosen
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .toggleable(selected, role = Role.Checkbox) { on -> chosen = if (on) chosen + row.id else chosen - row.id }
                                .padding(horizontal = 20.dp, vertical = 8.dp)
                                .testTag(HomeTestTags.vaultCandidate(row.id)),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AetherAvatar(row.avatar, size = 36.dp, contentDescription = null)
                            Text(
                                row.title,
                                style = AetherTheme.typography.body,
                                color = colors.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Checkbox(checked = selected, onCheckedChange = null)
                        }
                    }
                }
                if (candidates.isEmpty()) {
                    Text(
                        stringResource(R.string.home_vault_add_none),
                        style = AetherTheme.typography.body,
                        color = colors.inkSecondary,
                        modifier = Modifier.padding(20.dp),
                    )
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.home_vault_cancel)) }
                    TextButton(
                        onClick = { onMove(chosen) },
                        enabled = chosen.isNotEmpty(),
                        modifier = Modifier.testTag(HomeTestTags.VAULT_MOVE),
                    ) { Text(stringResource(R.string.home_vault_move, chosen.size)) }
                }
            }
        }
    }
}

private const val MIN_PIN = 4
private const val MAX_PIN = 12
