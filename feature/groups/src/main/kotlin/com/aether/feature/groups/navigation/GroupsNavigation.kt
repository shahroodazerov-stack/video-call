package com.aether.feature.groups.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Search
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable
import androidx.navigation.toRoute
import com.aether.core.common.navigation.AetherDestination
import com.aether.core.common.navigation.AetherNavigator
import com.aether.feature.groups.R
import com.aether.feature.groups.broadcast.BroadcastListRoute
import com.aether.feature.groups.channel.ChannelRoute
import com.aether.feature.groups.channel.CreateChannelRoute
import com.aether.feature.groups.common.GroupsRow
import com.aether.feature.groups.community.CommunitiesRoute
import com.aether.feature.groups.community.CommunityRoute
import com.aether.feature.groups.community.CreateCommunityRoute
import com.aether.feature.groups.create.CreateGroupRoute
import com.aether.feature.groups.device.GroupDeviceRows
import com.aether.feature.groups.export.ChatExportRoute
import com.aether.feature.groups.info.GroupHeaderUi
import com.aether.feature.groups.info.GroupInfoNavigation
import com.aether.feature.groups.info.GroupInfoRoute
import com.aether.feature.groups.invite.GroupInviteRoute
import com.aether.feature.groups.invite.JoinGroupRoute
import com.aether.feature.groups.location.ShareLocationRoute
import com.aether.feature.groups.mute.ChatMuteRoute
import com.aether.feature.groups.permissions.GroupPermissionsRoute
import com.aether.feature.groups.share.CreateEventRoute
import com.aether.feature.groups.share.EventRoute
import com.aether.feature.groups.share.ShareContactRoute

/**
 * Registers every `:feature:groups` destination. `:app` calls this inside its `NavHost`; navigation out of the
 * feature goes through [navigator] (cross-feature destinations are routed by `:app`).
 */
fun NavGraphBuilder.groupsGraph(navigator: AetherNavigator) {
    composable<AetherDestination.CreateGroup> {
        CreateGroupRoute(
            onBack = navigator::back,
            onCreated = { groupId -> navigator.navigate(AetherDestination.Chat(groupId), popUpToHome = true) },
        )
    }
    composable<AetherDestination.BroadcastList> {
        BroadcastListRoute(
            onBack = navigator::back,
            onSaved = { chatId -> navigator.navigate(AetherDestination.Chat(chatId), popUpToHome = true) },
            onDeleted = { navigator.navigate(AetherDestination.Home, popUpToHome = true) },
        )
    }
    composable<AetherDestination.GroupInfo> { entry ->
        val groupId = entry.toRoute<AetherDestination.GroupInfo>().groupId
        GroupInfoRoute(
            navigation = groupInfoNavigation(navigator, groupId),
            extraRows = { header -> GroupInfoPowerRows(header, navigator) },
        )
    }
    composable<AetherDestination.GroupPermissions> { GroupPermissionsRoute(onBack = navigator::back) }
    composable<AetherDestination.GroupInvite> { GroupInviteRoute(onBack = navigator::back) }
    composable<AetherDestination.Channel> {
        ChannelRoute(
            onBack = navigator::back,
            onOpenThread = { chatId, rootId -> navigator.navigate(AetherDestination.Thread(chatId, rootId)) },
            onOpenChat = { chatId, postId -> navigator.navigate(AetherDestination.Chat(chatId, focusMessageId = postId)) },
            onJoinDiscussion = { code -> navigator.navigate(AetherDestination.JoinGroup(code)) },
        )
    }
    composable<AetherDestination.CreateChannel> {
        CreateChannelRoute(
            onBack = navigator::back,
            onCreated = { id -> navigator.navigate(AetherDestination.Channel(id), popUpToHome = true) },
        )
    }
    composable<AetherDestination.ShareLocation> {
        ShareLocationRoute(onBack = navigator::back)
    }
    composable<AetherDestination.ShareContact> {
        ShareContactRoute(onBack = navigator::back)
    }
    composable<AetherDestination.CreateEvent> {
        CreateEventRoute(onBack = navigator::back)
    }
    composable<AetherDestination.CalendarEvent> {
        EventRoute(onBack = navigator::back)
    }
    composable<AetherDestination.ChatMute> {
        ChatMuteRoute(onBack = navigator::back, onCustomAlerts = { navigator.navigate(AetherDestination.Notifications) })
    }
    composable<AetherDestination.ChatExport> { ChatExportRoute(onBack = navigator::back) }
    composable<AetherDestination.Community> {
        CommunityRoute(onBack = navigator::back, onOpenChat = { chatId -> navigator.navigate(AetherDestination.Chat(chatId)) })
    }
    composable<AetherDestination.Communities> {
        CommunitiesRoute(
            onBack = navigator::back,
            onOpen = { id -> navigator.navigate(AetherDestination.Community(id)) },
            onCreate = { navigator.navigate(AetherDestination.CreateCommunity) },
        )
    }
    composable<AetherDestination.CreateCommunity> {
        CreateCommunityRoute(
            onBack = navigator::back,
            onCreated = { id -> navigator.navigate(AetherDestination.Community(id), popUpToHome = true) },
        )
    }
    composable<AetherDestination.JoinGroup> {
        JoinGroupRoute(
            onBack = navigator::back,
            onOpenGroup = { groupId -> navigator.navigate(AetherDestination.Chat(groupId), popUpToHome = true) },
        )
    }
}

private fun groupInfoNavigation(navigator: AetherNavigator, groupId: String) = GroupInfoNavigation(
    onBack = navigator::back,
    onOpenChat = { chatId -> navigator.navigate(AetherDestination.Chat(chatId)) },
    onLeft = { navigator.navigate(AetherDestination.Home, popUpToHome = true) },
    onPermissions = { navigator.navigate(AetherDestination.GroupPermissions(groupId)) },
    onInvite = { navigator.navigate(AetherDestination.GroupInvite(groupId)) },
    onCommunity = { communityId -> navigator.navigate(AetherDestination.Community(communityId)) },
    onReport = { userId -> navigator.navigate(AetherDestination.Report(userId, groupId)) },
)

/**
 * Rows later phases add to the group profile: shared media, per-chat notifications (117), export, and clearing or
 * deleting the chat on this device. Notifications and export are hidden once the user left the group.
 */
@Composable
private fun GroupInfoPowerRows(header: GroupHeaderUi, navigator: AetherNavigator) {
    // What was shared stays browsable after leaving: the messages are still on this device.
    GroupsRow(
        title = stringResource(R.string.groups_info_shared_media),
        icon = Icons.Rounded.PhotoLibrary,
        onClick = { navigator.navigate(AetherDestination.SharedMedia(header.id)) },
        modifier = Modifier.testTag("group-info-shared-media"),
    )
    GroupsRow(
        title = stringResource(R.string.groups_info_search),
        icon = Icons.Rounded.Search,
        onClick = { navigator.navigate(AetherDestination.Search(header.id)) },
        modifier = Modifier.testTag("group-info-search"),
    )
    if (header.isMember) {
        GroupsRow(
            title = stringResource(R.string.groups_info_notifications),
            icon = Icons.Rounded.Notifications,
            onClick = { navigator.navigate(AetherDestination.ChatMute(header.id)) },
            modifier = Modifier.testTag("group-info-notifications"),
        )
        GroupsRow(
            title = stringResource(R.string.groups_info_export),
            icon = Icons.Rounded.IosShare,
            onClick = { navigator.navigate(AetherDestination.ChatExport(header.id)) },
            modifier = Modifier.testTag("group-info-export"),
        )
    }
    GroupDeviceRows(
        chatId = header.id,
        isMember = header.isMember,
        onDeleted = { navigator.navigate(AetherDestination.Home, popUpToHome = true) },
    )
}
