package com.aether.feature.home

import androidx.activity.compose.ReportDrawnWhen
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.feature.home.ui.HomeActions
import com.aether.feature.home.ui.HomeEvents
import com.aether.feature.home.ui.HomeScreen
import com.aether.feature.home.ui.NotificationsOffBanner

@Composable
fun HomeRoute(actions: HomeActions, viewModel: HomeViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    // Time to full display (phase 182): the chat list has been hydrated from the encrypted database.
    ReportDrawnWhen { !state.loading }
    // An open vault never outlives the app going to the background.
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.lockVault() }
    val events = remember(viewModel) {
        HomeEvents(
            onSelectTab = viewModel::selectTab,
            onNewFolder = viewModel::newFolder,
            onEditFolder = viewModel::editFolder,
            onEditorChange = viewModel::updateEditor,
            onSaveFolder = viewModel::saveFolder,
            onDeleteFolder = viewModel::deleteFolder,
            onDismissEditor = viewModel::dismissEditor,
            onVaultPin = viewModel::submitVaultPin,
            onLockVault = viewModel::lockVault,
            onSwipe = viewModel::swipe,
            onPeek = viewModel::peek,
            onClosePeek = viewModel::closePeek,
            onAddToVault = viewModel::openVaultPicker,
            onCloseVaultPicker = viewModel::closeVaultPicker,
            onMoveToVault = viewModel::moveToVault,
            onRemoveFromVault = viewModel::removeFromVault,
        )
    }
    HomeScreen(state, actions, events = events, header = { NotificationsOffBanner() })
}
