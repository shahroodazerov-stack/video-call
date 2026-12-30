package com.aether.feature.auth.contacts

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import com.aether.core.designsystem.avatar.AetherAvatar
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.controls.AetherCeramicCard
import com.aether.core.designsystem.controls.AetherCrystalButton
import com.aether.core.designsystem.controls.AetherSecondaryCeramicButton
import com.aether.core.designsystem.glass.AetherGlassSurface
import com.aether.core.designsystem.permission.OpenAppSettingsButton
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.media.qr.QrCodeImage
import com.aether.feature.auth.R
import com.aether.feature.auth.phone.AuthTextField
import com.aether.feature.auth.phone.Body
import com.aether.feature.auth.phone.PrimaryButton
import com.aether.feature.auth.phone.Title
import com.aether.feature.auth.ui.AuthAtelierBackground
import com.aether.feature.auth.ui.AuthBackOrb

object AddContactTestTags {
    const val ROOT = "add-contact"
    const val LIST = "add-contact-list"
    const val BACK = "add-contact-back"
    const val FIND = "add-contact-find"
    const val DISCOVERY_STATUS = "add-contact-discovery-status"
    const val USERNAME = "add-contact-username"
    const val ADD = "add-contact-add"
    const val ADD_STATUS = "add-contact-add-status"
    const val MY_CODE = "add-contact-my-code"
    const val SCAN = "add-contact-scan"
    const val SCANNER = "add-contact-scanner"
    const val SCANNER_CLOSE = "add-contact-scanner-close"
    fun contact(id: String) = "add-contact-row-$id"
}

@Stable
class AddContactActions(
    val onFindContacts: () -> Unit,
    val onUsernameChanged: (String) -> Unit,
    val onAddUsername: () -> Unit,
    val onScan: () -> Unit,
    val onCloseScanner: () -> Unit,
    val onOpenContact: (String) -> Unit,
    val onBack: () -> Unit,
)

@Composable
fun AddContactScreen(
    state: AddContactUiState,
    actions: AddContactActions,
    modifier: Modifier = Modifier,
    scanner: @Composable (Modifier) -> Unit = {},
) {
    val colors = AetherTheme.colors
    Box(modifier.fillMaxSize().testTag(AddContactTestTags.ROOT)) {
        AuthAtelierBackground(spotlightYFraction = 0.16f)
        LazyColumn(
            Modifier.fillMaxSize().safeDrawingPadding().testTag(AddContactTestTags.LIST),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AuthBackOrb(
                        onClick = actions.onBack,
                        contentDescription = stringResource(R.string.link_back),
                        modifier = Modifier.testTag(AddContactTestTags.BACK),
                    )
                    Title(stringResource(R.string.contacts_title))
                    Body(stringResource(R.string.contacts_body))
                }
            }
            item { DiscoverySection(state.discovery, actions) }
            item { UsernameSection(state, actions) }
            item { CodeSection(state.selfCode, actions) }
            item { SectionLabel(stringResource(R.string.contacts_on_aether, state.contacts.size)) }
            if (state.contacts.isEmpty()) {
                item { Text(stringResource(R.string.contacts_empty), style = AetherTheme.typography.body, color = colors.inkSecondary) }
            }
            items(state.contacts, key = { it.id }) { ContactItem(it) { actions.onOpenContact(it.id) } }
        }
        if (state.scanning) ScannerOverlay(actions, scanner)
    }
    BackHandler(enabled = state.scanning) { actions.onCloseScanner() }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = AetherTheme.typography.labelSmall,
        color = AetherTheme.colors.inkSecondary,
        modifier = Modifier.semantics { heading() },
    )
}

@Composable
private fun StatusText(text: String, color: Color, tag: String) {
    Text(
        text,
        style = AetherTheme.typography.bodySmall,
        color = color,
        modifier = Modifier.testTag(tag).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun DiscoverySection(status: DiscoveryStatus, actions: AddContactActions) {
    val colors = AetherTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val running = status == DiscoveryStatus.Running
        PrimaryButton(
            text = stringResource(R.string.contacts_find),
            enabled = !running,
            tag = AddContactTestTags.FIND,
            onClick = actions.onFindContacts,
            loading = running,
        )
        val (text, color) = when (status) {
            DiscoveryStatus.Idle -> null to colors.ink
            DiscoveryStatus.Running -> stringResource(R.string.contacts_finding) to colors.inkSecondary
            is DiscoveryStatus.Done ->
                pluralStringResource(R.plurals.contacts_found, status.checked, status.checked, status.found) to colors.ink
            DiscoveryStatus.PermissionDenied -> stringResource(R.string.contacts_denied) to colors.inkSecondary
            DiscoveryStatus.Failed -> stringResource(R.string.contacts_failed) to colors.error
        }
        if (text != null) StatusText(text, color, AddContactTestTags.DISCOVERY_STATUS)
        if (status == DiscoveryStatus.PermissionDenied) OpenAppSettingsButton()
    }
}

@Composable
private fun UsernameSection(state: AddContactUiState, actions: AddContactActions) {
    val colors = AetherTheme.colors
    AetherCeramicCard(shape = SectionCardShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                AuthTextField(
                    value = state.username,
                    onValueChange = actions.onUsernameChanged,
                    label = stringResource(R.string.contacts_username),
                    modifier = Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Ascii,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (state.canAddUsername) actions.onAddUsername() }),
                    fieldTag = AddContactTestTags.USERNAME,
                    textDirection = TextDirection.Ltr,
                )
                AetherCrystalButton(
                    text = stringResource(R.string.contacts_add),
                    onClick = actions.onAddUsername,
                    enabled = state.canAddUsername,
                    modifier = Modifier.padding(bottom = 2.dp).testTag(AddContactTestTags.ADD),
                )
            }
            val (text, color) = when (state.addStatus) {
                AddStatus.Idle, AddStatus.Searching -> null to colors.inkSecondary
                AddStatus.Added -> stringResource(R.string.contacts_added) to colors.online
                AddStatus.NotFound -> stringResource(R.string.contacts_not_found) to colors.error
                AddStatus.Self -> stringResource(R.string.contacts_self) to colors.inkSecondary
                AddStatus.InvalidCode -> stringResource(R.string.contacts_invalid_code) to colors.error
                AddStatus.CameraDenied -> stringResource(R.string.contacts_camera_denied) to colors.inkSecondary
                AddStatus.Failed -> stringResource(R.string.contacts_failed) to colors.error
            }
            if (text != null) StatusText(text, color, AddContactTestTags.ADD_STATUS)
            if (state.addStatus == AddStatus.CameraDenied) OpenAppSettingsButton()
        }
    }
}

@Composable
private fun CodeSection(selfCode: String?, actions: AddContactActions) {
    AetherCeramicCard(shape = SectionCardShape, modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SectionLabel(stringResource(R.string.contacts_my_code))
            if (selfCode != null) {
                QrCodeImage(
                    text = selfCode,
                    dark = Color(DARK_MODULES),
                    light = Color.White,
                    contentDescription = stringResource(R.string.contacts_my_code_description),
                    modifier = Modifier.size(200.dp).clip(RoundedCornerShape(20.dp)).testTag(AddContactTestTags.MY_CODE),
                )
            }
            AetherSecondaryCeramicButton(
                text = stringResource(R.string.contacts_scan),
                onClick = actions.onScan,
                modifier = Modifier.testTag(AddContactTestTags.SCAN),
            )
        }
    }
}

@Composable
private fun ContactItem(contact: ContactRow, onClick: () -> Unit) {
    val colors = AetherTheme.colors
    AetherCeramicCard(
        shape = ContactCardShape,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().testTag(AddContactTestTags.contact(contact.id)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val model = AvatarUiModel(
                id = contact.id,
                displayName = contact.displayName.ifBlank { "?" },
                imageUrl = contact.avatarPath?.let { "file://$it" },
            )
            AetherAvatar(model, size = 44.dp, contentDescription = null)
            Column(Modifier.weight(1f)) {
                Text(contact.displayName, style = AetherTheme.typography.bodyEmphasis, color = colors.ink)
                val detail = contact.username?.let { "$LTR_ISOLATE@$it$POP_ISOLATE" }
                    ?: contact.phone?.let { "$LTR_ISOLATE$it$POP_ISOLATE" }
                if (detail != null) Text(detail, style = AetherTheme.typography.bodySmall, color = colors.inkSecondary)
            }
        }
    }
}

@Composable
private fun ScannerOverlay(actions: AddContactActions, scanner: @Composable (Modifier) -> Unit) {
    Box(Modifier.fillMaxSize().background(Color.Black).testTag(AddContactTestTags.SCANNER)) {
        scanner(Modifier.fillMaxSize())
        AetherGlassSurface(
            shape = RoundedCornerShape(24.dp),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(20.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.contacts_scan_hint), color = AetherTheme.colors.ink, style = AetherTheme.typography.body)
                AetherSecondaryCeramicButton(
                    text = stringResource(R.string.contacts_scan_close),
                    onClick = actions.onCloseScanner,
                    modifier = Modifier.testTag(AddContactTestTags.SCANNER_CLOSE),
                )
            }
        }
    }
}

private val SectionCardShape = RoundedCornerShape(24.dp)
private val ContactCardShape = RoundedCornerShape(20.dp)
private const val DARK_MODULES = 0xFF0B1020
private const val LTR_ISOLATE = "\u2066"
private const val POP_ISOLATE = "\u2069"
