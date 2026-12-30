package com.aether.feature.groups.testing

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import com.aether.core.database.model.GroupRole
import com.aether.core.designsystem.avatar.AvatarUiModel
import com.aether.core.designsystem.theme.AetherPalette
import com.aether.core.designsystem.theme.AetherTheme
import com.aether.core.designsystem.theme.LocalAetherWallpaper
import com.aether.core.designsystem.theme.prefs.WallpaperSettings
import com.aether.core.sync.groups.AdminAction
import com.aether.core.sync.groups.GroupAction
import com.aether.core.sync.groups.GroupPolicyFlags
import com.aether.core.sync.groups.SlowMode
import com.aether.core.sync.share.RsvpResponse
import com.aether.feature.groups.channel.ChannelPostUi
import com.aether.feature.groups.channel.ChannelUiState
import com.aether.feature.groups.channel.ReactionChipUi
import com.aether.feature.groups.common.GroupAvatarUi
import com.aether.feature.groups.community.CommunityUiState
import com.aether.feature.groups.community.CreateCommunityUiState
import com.aether.feature.groups.community.TopicUi
import com.aether.feature.groups.create.ContactUi
import com.aether.feature.groups.info.GroupHeaderUi
import com.aether.feature.groups.info.MemberUi
import com.aether.feature.groups.invite.GroupInviteUiState
import com.aether.feature.groups.invite.JoinRequestUi
import com.aether.feature.groups.invite.QrMatrix
import com.aether.feature.groups.location.PositionUi
import com.aether.feature.groups.location.ShareLocationUiState
import com.aether.feature.groups.permissions.AdminLogRowUi
import com.aether.feature.groups.permissions.GroupPermissionsUiState
import com.aether.feature.groups.permissions.LogPersonUi
import com.aether.feature.groups.permissions.PermissionToggleUi
import com.aether.feature.groups.share.CreateEventUiState
import com.aether.feature.groups.share.EventUiState
import com.aether.feature.groups.share.PickedContactUi
import com.aether.feature.groups.share.RsvpRowUi
import com.aether.feature.groups.share.ShareContactUiState
import com.aether.feature.groups.share.ShareableContact
import java.time.LocalDate
import java.time.LocalTime
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList

/** Theme × direction variants used by every `:feature:groups` golden. */
enum class GroupsVariant(val palette: AetherPalette, val rtl: Boolean) {
    Light(AetherPalette.Day, false),
    Dark(AetherPalette.Night, false),
    Rtl(AetherPalette.Night, true),
}

/** Wraps screens under test in the Aether theme with a static (low-power) wallpaper so Compose reaches idle. */
@Composable
fun GroupsUnderTest(variant: GroupsVariant = GroupsVariant.Dark, content: @Composable () -> Unit) {
    AetherTheme(palette = variant.palette) {
        CompositionLocalProvider(
            LocalAetherWallpaper provides WallpaperSettings(lowPower = true),
            LocalLayoutDirection provides if (variant.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            content = content,
        )
    }
}

/** Deterministic sample people (ULID-shaped ids) shared by the screen tests. */
object GroupSamples {
    const val GROUP_ID = "01J9Z3K4M5N6P7Q8R9S0T1V2W3"
    val names = listOf("Amara Okafor", "Björn Lindqvist", "Chen Wei", "Dalia Haddad", "Emeka Nwosu", "Farah Siddiqui")

    fun userId(index: Int): String = "01J9Z3K4M5N6P7Q8R9S0T1V2" + ('A' + index) + "Z"

    val contacts = names.mapIndexed { i, name -> ContactUi(userId(i), name, name.substringBefore(' ').lowercase(), null) }

    val members = listOf(
        MemberUi("self", "You", "me", null, GroupRole.OWNER, isSelf = true),
        MemberUi(userId(0), names[0], "amara", null, GroupRole.ADMIN, isSelf = false),
        MemberUi(userId(1), names[1], "bjorn", null, GroupRole.MODERATOR, isSelf = false),
        MemberUi(userId(2), names[2], null, null, GroupRole.MEMBER, isSelf = false),
        MemberUi(userId(3), names[3], "dalia", null, GroupRole.MEMBER, isSelf = false),
    )

    fun permissions(canEdit: Boolean = true) = GroupPermissionsUiState(
        loading = false,
        groupName = "Lisbon trip",
        canEdit = canEdit,
        toggles = GroupPolicyFlags.TOGGLES.map {
            PermissionToggleUi(it, it == GroupAction.SEND_MESSAGES || it == GroupAction.CREATE_POLLS)
        }.toImmutableList(),
        slowMode = SlowMode.THIRTY_SECONDS,
        joinApproval = true,
        log = if (canEdit) {
            persistentListOf(
                AdminLogRowUi(
                    "3",
                    LogPersonUi(names[0]),
                    AdminAction.MEMBER_REMOVED,
                    persistentListOf(LogPersonUi(null)),
                    null,
                    "12/17/26, 9:41 AM",
                ),
                AdminLogRowUi(
                    "2",
                    LogPersonUi(null, isSelf = true),
                    AdminAction.POLICY_CHANGED,
                    persistentListOf(),
                    null,
                    "12/17/26, 9:12 AM",
                ),
                AdminLogRowUi(
                    "1",
                    LogPersonUi(null, isSelf = true),
                    AdminAction.ROLE_CHANGED,
                    persistentListOf(LogPersonUi(names[0])),
                    "ADMIN",
                    "12/16/26, 6:03 PM",
                ),
            )
        } else {
            persistentListOf()
        },
    )

    const val INVITE_URI = "aether://join/01J9Z3K4M5N6P7Q8R9S0T1V2W3.01J9Z3K4M5N6P7Q8R9S0T1V2AZ.q7Vd2xL0aT9cR4mNp1sWbg"

    fun invite(withLink: Boolean = true, requests: Int = 2) = GroupInviteUiState(
        loading = false,
        groupName = "Lisbon trip",
        avatar = header().avatar,
        isAdmin = true,
        canApprove = true,
        joinApproval = true,
        link = if (withLink) INVITE_URI else null,
        qr = if (withLink) QrMatrix.encode(INVITE_URI) else null,
        requests = names.drop(4).take(requests).mapIndexed { i, name ->
            JoinRequestUi(userId(4 + i), name, name.substringBefore(' ').lowercase(), null)
        }.toImmutableList(),
    )

    fun community(admin: Boolean = true) = CommunityUiState(
        loading = false,
        name = "Alfama neighbours",
        description = "Block 7 and around",
        isAdmin = admin,
        announcement = TopicUi(userId(20), "Alfama neighbours", 128, isAnnouncement = true),
        topics = listOf("General" to 128, "Events" to 64, "Marketplace" to 97, "Lost & found" to 31)
            .mapIndexed { i, (name, count) -> TopicUi(userId(10 + i), name, count, isAnnouncement = false) }
            .toImmutableList(),
    )

    fun createCommunity() = CreateCommunityUiState(
        name = "Alfama neighbours",
        description = "Block 7 and around",
        contacts = contacts.toImmutableList(),
        selected = contacts.take(2).map { it.userId }.toImmutableList(),
        topics = persistentListOf("General", "Events"),
    )

    fun channel(owner: Boolean = false, subscribed: Boolean = true) = ChannelUiState(
        loading = false,
        known = true,
        name = "Daily Lisbon",
        handle = "daily_lisbon",
        description = "Tram times, events and the best pastéis",
        subscribers = 12_480,
        isOwner = owner,
        subscribed = subscribed,
        link = if (owner) "aether://channel/$GROUP_ID.${userId(0)}" else null,
        posts = persistentListOf(
            ChannelPostUi(
                userId(30),
                "Tram 28 is running again after the works on Rua da Graça.",
                "12/17/26, 9:41 AM",
                3_210,
                persistentListOf(ReactionChipUi("\uD83D\uDD25", 214), ReactionChipUi("\uD83D\uDC4D", 87)),
                hasComments = true,
            ),
            ChannelPostUi(
                userId(31),
                "Fado night at Tasca do Chico on Friday — doors at 21:00.",
                "12/16/26, 6:03 PM",
                5_877,
                persistentListOf(),
                hasComments = true,
            ),
        ),
    )

    fun location(live: Boolean = false) = ShareLocationUiState(
        permissionGranted = true,
        position = PositionUi(38.71388, -9.13945, 18f),
        label = if (live) "" else "Miradouro de Santa Luzia",
        liveUntil = if (live) "11:41 AM" else null,
    )

    fun shareContact() = ShareContactUiState(
        contacts = persistentListOf(
            ShareableContact(userId(1), "Ana Silva", "ana"),
            ShareableContact(userId(2), "Bruno Costa", null),
            ShareableContact(userId(3), "Inês Duarte", "ines.d"),
        ),
    )

    fun pickedContact() = ShareContactUiState(
        picked = PickedContactUi(
            "Rui Costa",
            persistentListOf("+351 912 345 678", "+351 213 000 000"),
            persistentListOf("rui@example.org"),
            "Livraria Bertrand",
        ),
    )

    fun createEvent() = CreateEventUiState(
        title = "December meetup",
        date = LocalDate.of(2026, 12, 20),
        time = LocalTime.of(18, 0),
        location = "Livraria Bertrand, Chiado",
        dateLabel = "Dec 20, 2026",
        timeLabel = "6:00 PM",
    )

    fun event() = EventUiState(
        loading = false,
        title = "December meetup",
        whenText = "Sunday, December 20, 2026 · 6:00 PM – 8:00 PM",
        location = "Livraria Bertrand, Chiado",
        notes = "Bring the book you finished this month.",
        organizer = "Ana Silva",
        mine = RsvpResponse.GOING,
        going = 2,
        maybe = 1,
        responses = persistentListOf(
            RsvpRowUi(userId(2), "Bruno Costa", RsvpResponse.GOING),
            RsvpRowUi(userId(0), "You", RsvpResponse.GOING),
            RsvpRowUi(userId(3), "Inês Duarte", RsvpResponse.MAYBE),
        ),
    )

    fun header(role: GroupRole = GroupRole.OWNER, pending: Int = 0) = GroupHeaderUi(
        id = GROUP_ID,
        name = "Lisbon trip",
        description = "Flights, hotels and the dinner plan",
        avatar = GroupAvatarUi(
            GROUP_ID,
            "Lisbon trip",
            null,
            persistentListOf(*names.take(4).map { AvatarUiModel(it, it, null) }.toTypedArray()),
        ),
        memberCount = 5,
        isMember = true,
        selfRole = role,
        canEditInfo = role == GroupRole.OWNER || role == GroupRole.ADMIN,
        canAddMembers = role == GroupRole.OWNER || role == GroupRole.ADMIN,
        isAdmin = role == GroupRole.OWNER || role == GroupRole.ADMIN,
        isStaff = role != GroupRole.MEMBER,
        pendingJoinRequests = pending,
        isAnnouncement = false,
        communityId = null,
    )
}
