package com.aether.feature.settings.backup

import androidx.credentials.exceptions.GetCredentialCancellationException
import com.aether.core.crypto.backup.BackupCredential
import com.aether.core.crypto.backup.KdfDescriptor
import com.aether.core.crypto.backup.RecoveryKey
import com.aether.core.crypto.primitives.Argon2Params
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RestoreBackupViewModelTest {
    private val coordinator = mockk<BackupCoordinator>()
    private val relyingParty = mockk<BackupRelyingParty> { every { rpId } returns "chat.example" }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun descriptor(type: KdfDescriptor.Type) = KdfDescriptor(type, ByteArray(16), Argon2Params(iterations = 1, memoryKiB = 64))

    private fun viewModel() = RestoreBackupViewModel(coordinator, relyingParty, mockk())

    @Test
    fun `sign-up goes straight on when there is nothing to restore`() = runTest {
        coEvery { coordinator.findBackup() } returns null
        assertEquals(RestoreStep.Done, viewModel().state.value.step)
    }

    @Test
    fun `an unknown answer is not taken for no backup`() = runTest {
        coEvery { coordinator.findBackup() } throws IOException("offline")
        val vm = viewModel()
        assertEquals(RestoreStep.Unreachable, vm.state.value.step)
        coEvery { coordinator.findBackup() } returns descriptor(KdfDescriptor.Type.RECOVERY_KEY_ARGON2ID)
        vm.check()
        assertEquals(RestoreUiState(RestoreStep.Offer, withPasskey = false), vm.state.value)
        vm.skip()
        assertEquals(RestoreStep.Done, vm.state.value.step)
    }

    @Test
    fun `a wrong key can be corrected and a restore in progress cannot be skipped`() = runTest {
        coEvery { coordinator.findBackup() } returns descriptor(KdfDescriptor.Type.RECOVERY_KEY_ARGON2ID)
        val vm = viewModel()
        vm.restoreWithKey("half a key")
        assertEquals(RestoreError.NotAKey, vm.state.value.error)

        coEvery { coordinator.restore(any(), any(), any(), any()) } returns RestoreOutcome.WrongKey
        vm.restoreWithKey(RecoveryKey.generate().formatted())
        assertEquals(RestoreUiState(RestoreStep.Offer, error = RestoreError.WrongKey), vm.state.value)

        val finish = CompletableDeferred<Unit>()
        coEvery { coordinator.restore(any(), any(), any(), any()) } coAnswers {
            arg<(Long, Long) -> Unit>(3)(50, 200)
            finish.await()
            RestoreOutcome.Restored
        }
        vm.restoreWithKey(RecoveryKey.generate().formatted())
        assertEquals(0.25f, vm.state.value.progress)
        vm.skip()
        assertEquals(RestoreStep.Restoring, vm.state.value.step)
        finish.complete(Unit)
        assertEquals(RestoreStep.Done, vm.state.value.step)
    }

    @Test
    fun `a passkey opens the backup it protects`() = runTest {
        coEvery { coordinator.findBackup() } returns descriptor(KdfDescriptor.Type.PASSKEY_PRF)
        coEvery { coordinator.restore(any(), any(), any(), any()) } returns RestoreOutcome.Restored
        val vm = viewModel()
        assertTrue(vm.state.value.withPasskey)
        vm.startPasskey()
        assertNotNull(vm.state.value.pendingPasskeyRequestJson)
        vm.onPasskeyResult(Result.failure(GetCredentialCancellationException()))
        assertNull(vm.state.value.pendingPasskeyRequestJson)
        assertNull(vm.state.value.error)

        val output = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 3 })
        vm.onPasskeyResult(Result.success("""{"id":"cred","clientExtensionResults":{"prf":{"results":{"first":"$output"}}}}"""))
        assertEquals(RestoreStep.Done, vm.state.value.step)
        coVerify { coordinator.restore(any(), ofType<BackupCredential.PasskeyPrf>(), "cred", any()) }
    }
}
