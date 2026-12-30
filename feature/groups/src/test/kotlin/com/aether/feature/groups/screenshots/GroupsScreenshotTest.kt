package com.aether.feature.groups.screenshots

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.paging.PagingData
import androidx.paging.compose.collectAsLazyPagingItems
import com.aether.core.database.model.GroupRole
import com.aether.core.sync.chat.MuteDuration
import com.aether.feature.groups.channel.ChannelScreen
import com.aether.feature.groups.community.CommunityScreen
import com.aether.feature.groups.community.CreateCommunityScreen
import com.aether.feature.groups.create.CreateGroupScreen
import com.aether.feature.groups.create.CreateGroupStep
import com.aether.feature.groups.create.CreateGroupUiState
import com.aether.feature.groups.export.ChatExportScreen
import com.aether.feature.groups.export.ChatExportUiState
import com.aether.feature.groups.export.ExportOutcome
import com.aether.feature.groups.info.GroupInfoScreen
import com.aether.feature.groups.info.GroupInfoUiState
import com.aether.feature.groups.invite.GroupInviteScreen
import com.aether.feature.groups.invite.JoinGroupScreen
import com.aether.feature.groups.invite.JoinGroupUiState
import com.aether.feature.groups.location.ShareLocationScreen
import com.aether.feature.groups.mute.ChatMuteScreen
import com.aether.feature.groups.mute.ChatMuteUiState
import com.aether.feature.groups.permissions.GroupPermissionsScreen
import com.aether.feature.groups.share.CreateEventScreen
import com.aether.feature.groups.share.EventScreen
import com.aether.feature.groups.share.ShareContactScreen
import com.aether.feature.groups.testing.GroupSamples
import com.aether.feature.groups.testing.GroupsUnderTest
import com.aether.feature.groups.testing.GroupsVariant
import com.aether.feature.groups.testing.RecordingChannelActions
import com.aether.feature.groups.testing.RecordingCommunityActions
import com.aether.feature.groups.testing.RecordingCreateActions
import com.aether.feature.groups.testing.RecordingExportActions
import com.aether.feature.groups.testing.RecordingInfoActions
import com.aether.feature.groups.testing.RecordingInviteActions
import com.aether.feature.groups.testing.RecordingLocationActions
import com.aether.feature.groups.testing.RecordingMuteActions
import com.aether.feature.groups.testing.RecordingPermissionsActions
import com.aether.feature.groups.testing.RecordingShareActions
import com.aether.feature.groups.testing.recordingNavigation
import com.github.takahirom.roborazzi.captureRoboImage
import kotlinx.collections.immutable.toPersistentList
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Screens covered by the `:feature:groups` goldens (one entry per phase surface). */
enum class GroupsScenario {
    CreateMembers,
    CreateDetails,
    GroupInfoOwner,
    PermissionsAdmin,
    InviteAdmin,
    JoinRequest,
    Community,
    CreateCommunity,
    ChannelSubscriber,
    ChannelOwner,
    ShareLocation,
    LiveLocation,
    ShareContact,
    PickedContact,
    CreateEvent,
    Event,
    ChatMute,
    ChatExport,
}

/**
 * Golden screenshots of the groups feature (light, dark, right-to-left). Record with
 * `./gradlew :feature:groups:recordRoborazziDebug`, verify with `:feature:groups:verifyRoborazziDebug`.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h891dp-xhdpi")
class GroupsScreenshotTest(private val scenario: GroupsScenario, private val variant: GroupsVariant) {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun snapshot() {
        rule.mainClock.autoAdvance = false
        rule.setContent { GroupsUnderTest(variant) { Scenario(scenario) } }
        rule.mainClock.advanceTimeBy(SETTLE_MILLIS)
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("src/test/snapshots/groups/${variant.name}/${scenario.name}.png")
    }

    companion object {
        private const val SETTLE_MILLIS = 2_000L

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}_{1}")
        fun parameters(): List<Array<Any>> =
            GroupsScenario.entries.flatMap { scenario -> GroupsVariant.entries.map { arrayOf(scenario, it) } }
    }
}

@Composable
private fun Scenario(scenario: GroupsScenario) {
    when (scenario) {
        GroupsScenario.CreateMembers -> CreateGroupScreen(
            state = CreateGroupUiState(
                contacts = GroupSamples.contacts.toPersistentList(),
                selected = GroupSamples.contacts.take(2).toPersistentList(),
            ),
            actions = RecordingCreateActions(),
        )
        GroupsScenario.CreateDetails -> CreateGroupScreen(
            state = CreateGroupUiState(
                step = CreateGroupStep.Details,
                selected = GroupSamples.contacts.take(3).toPersistentList(),
                name = "Lisbon trip",
                description = "Flights, hotels and the dinner plan",
            ),
            actions = RecordingCreateActions(),
        )
        GroupsScenario.GroupInfoOwner -> {
            val members = remember { flowOf(PagingData.from(GroupSamples.members)) }.collectAsLazyPagingItems()
            GroupInfoScreen(
                state = GroupInfoUiState(loading = false, header = GroupSamples.header(GroupRole.OWNER, pending = 2)),
                members = members,
                actions = RecordingInfoActions(),
                navigation = recordingNavigation(mutableListOf()),
                snackbar = remember { SnackbarHostState() },
                onPickIcon = {},
            )
        }
        GroupsScenario.PermissionsAdmin -> GroupPermissionsScreen(
            state = GroupSamples.permissions(),
            actions = RecordingPermissionsActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
        )
        GroupsScenario.InviteAdmin -> GroupInviteScreen(
            state = GroupSamples.invite(),
            actions = RecordingInviteActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onShare = {},
            onCopy = {},
        )
        GroupsScenario.JoinRequest -> JoinGroupScreen(
            state = JoinGroupUiState(groupId = GroupSamples.GROUP_ID),
            onBack = {},
            onRequest = {},
            onOpenGroup = {},
            snackbar = remember { SnackbarHostState() },
        )
        GroupsScenario.Community -> CommunityScreen(
            GroupSamples.community(),
            RecordingCommunityActions(),
            onBack = {},
            onOpenChat = {},
            snackbar = remember { SnackbarHostState() },
        )
        GroupsScenario.ChannelSubscriber -> ChannelScreen(
            GroupSamples.channel(),
            RecordingChannelActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onShare = {},
        )
        GroupsScenario.ChannelOwner -> ChannelScreen(
            GroupSamples.channel(owner = true).copy(draft = "Sunset at Miradouro da Senhora do Monte"),
            RecordingChannelActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onShare = {},
        )
        GroupsScenario.ShareLocation -> ShareLocationScreen(
            GroupSamples.location(),
            RecordingLocationActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onRequestPermission = {},
        )
        GroupsScenario.LiveLocation -> ShareLocationScreen(
            GroupSamples.location(live = true),
            RecordingLocationActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onRequestPermission = {},
        )
        GroupsScenario.ShareContact -> ShareContactScreen(
            GroupSamples.shareContact(),
            RecordingShareActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onPickPhoneContact = {},
        )
        GroupsScenario.PickedContact -> ShareContactScreen(
            GroupSamples.pickedContact(),
            RecordingShareActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
            onPickPhoneContact = {},
        )
        GroupsScenario.CreateEvent -> CreateEventScreen(
            GroupSamples.createEvent(),
            RecordingShareActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
        )
        GroupsScenario.Event -> EventScreen(GroupSamples.event(), RecordingShareActions(), onBack = {}, onAddToCalendar = {})
        GroupsScenario.ChatMute -> ChatMuteScreen(
            ChatMuteUiState(MuteDuration.HOURS_8, until = "12/17/26, 6:41 PM", notifyOnMentions = true),
            RecordingMuteActions(),
            onBack = {},
            onCustomAlerts = {},
        )
        GroupsScenario.ChatExport -> ChatExportScreen(
            ChatExportUiState(outcome = ExportOutcome.Done(messages = 1_284, mediaFiles = 37, skippedMedia = 2)),
            RecordingExportActions(),
            onBack = {},
        )
        GroupsScenario.CreateCommunity -> CreateCommunityScreen(
            GroupSamples.createCommunity(),
            RecordingCommunityActions(),
            onBack = {},
            snackbar = remember { SnackbarHostState() },
        )
    }
}
