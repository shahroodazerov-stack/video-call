package com.aether.feature.auth.contacts

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aether.core.designsystem.permission.hasPermission
import com.aether.core.media.qr.QrScanner

@Composable
fun AddContactRoute(onOpenContact: (String) -> Unit, onBack: () -> Unit, viewModel: AddContactViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val contactsPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), viewModel::onContactsPermission)
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) viewModel.setScanning(true) else viewModel.onCameraDenied()
    }
    val actions = remember(viewModel) {
        AddContactActions(
            onFindContacts = {
                if (context.hasPermission(Manifest.permission.READ_CONTACTS)) {
                    viewModel.onContactsPermission(true)
                } else {
                    contactsPermission.launch(Manifest.permission.READ_CONTACTS)
                }
            },
            onUsernameChanged = viewModel::onUsernameChanged,
            onAddUsername = viewModel::addUsername,
            onScan = {
                if (context.hasPermission(Manifest.permission.CAMERA)) {
                    viewModel.setScanning(true)
                } else {
                    cameraPermission.launch(Manifest.permission.CAMERA)
                }
            },
            onCloseScanner = { viewModel.setScanning(false) },
            onOpenContact = onOpenContact,
            onBack = onBack,
        )
    }
    AddContactScreen(state, actions, scanner = { modifier -> QrScanner(onScanned = viewModel::onScanned, modifier = modifier) })
}
