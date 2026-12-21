package com.aether.feature.auth.profile

import android.net.Uri
import com.aether.feature.auth.testing.FakeAvatarProcessor
import com.aether.feature.auth.testing.FakeProfileRepository
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileSetupViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val repository = FakeProfileRepository()
    private val processor = FakeAvatarProcessor()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun viewModel() = ProfileSetupViewModel(repository, processor)

    private fun test(block: suspend TestScope.() -> Unit) = runTest(dispatcher) { block() }

    @Test
    fun prefillsFromTheExistingProfileAndRequiresAName() = test {
        repository.profile = SelfProfile("Ada", "ada", "Hi", "/data/avatar.webp")
        val vm = viewModel()
        val state = vm.state.value
        assertFalse(state.loading)
        assertEquals("Ada", state.displayName)
        assertEquals(UsernameStatus.Available, state.usernameStatus)
        assertTrue(state.hasAvatar)

        vm.onNameChanged("   ")
        assertFalse(vm.state.value.canSave)
        vm.save()
        assertEquals(ProfileError.NameRequired, vm.state.value.error)
        assertTrue(repository.saved.isEmpty())
    }

    @Test
    fun usernameIsValidatedLocallyThenCheckedAfterThePause() = test {
        val vm = viewModel()
        vm.onUsernameChanged("1x")
        assertEquals(UsernameStatus.Invalid, vm.state.value.usernameStatus)
        assertTrue(repository.checks.isEmpty())

        vm.onUsernameChanged("@Ada")
        assertEquals("Ada", vm.state.value.username)
        assertEquals(UsernameStatus.Checking, vm.state.value.usernameStatus)
        vm.onUsernameChanged("@Ada_L")
        advanceTimeBy(ProfileSetupViewModel.CHECK_DEBOUNCE_MS + 1)
        assertEquals(listOf("ada_l"), repository.checks)
        assertEquals(UsernameStatus.Available, vm.state.value.usernameStatus)

        vm.onUsernameChanged("taken_name")
        advanceTimeBy(ProfileSetupViewModel.CHECK_DEBOUNCE_MS + 1)
        assertEquals(UsernameStatus.Taken, vm.state.value.usernameStatus)
        assertFalse(vm.state.value.canSave)

        repository.offline = true
        vm.onUsernameChanged("grace")
        advanceTimeBy(ProfileSetupViewModel.CHECK_DEBOUNCE_MS + 1)
        assertEquals(UsernameStatus.Unverified, vm.state.value.usernameStatus)

        vm.onUsernameChanged("")
        assertEquals(UsernameStatus.Empty, vm.state.value.usernameStatus)
    }

    @Test
    fun aboutIsSingleLineAndCapped() = test {
        val vm = viewModel()
        vm.onAboutChanged("a\nb" + "x".repeat(300))
        assertEquals(ProfileSetupViewModel.MAX_ABOUT, vm.state.value.about.length)
        assertTrue(vm.state.value.about.startsWith("a b"))
    }

    @Test
    fun studioCropsTheChosenPhotoWithALivePreviewRect() = test {
        val vm = viewModel()
        vm.onPhotoChosen(Uri.parse("content://media/1"))
        val studio = checkNotNull(vm.state.value.studio)
        assertEquals(1200, studio.crop.imageWidth)
        assertEquals(800f, studio.rect.size, 0.01f)

        vm.onZoomChanged(2f)
        vm.onCropGesture(panX = 0.1f, panY = 0f, zoomChange = 1f)
        val moved = checkNotNull(vm.state.value.studio)
        assertEquals(2f, moved.crop.zoom, 0.001f)
        assertEquals(400f, moved.rect.size, 0.01f)
        assertTrue("panning right shows more of the left side", moved.rect.left < 400f)

        vm.onCropConfirmed()
        assertNull(vm.state.value.studio)
        assertNotNull(vm.state.value.avatar)
        assertEquals(listOf(moved.rect), processor.rendered)

        vm.onNameChanged("Ada")
        vm.save()
        val (draft, avatar) = repository.saved.single()
        assertEquals(ProfileDraft("Ada", null, null), draft)
        assertNotNull(avatar)
    }

    @Test
    fun cancellingTheStudioOrRemovingThePhotoSavesNoAvatar() = test {
        val vm = viewModel()
        vm.onPhotoChosen(Uri.parse("content://media/1"))
        vm.onStudioCancelled()
        assertNull(vm.state.value.studio)
        assertNull(vm.state.value.avatar)

        vm.onPhotoChosen(Uri.parse("content://media/2"))
        vm.onCropConfirmed()
        vm.onRemovePhoto()
        vm.onNameChanged("Ada")
        vm.save()
        assertNull(repository.saved.single().second)
    }

    @Test
    fun unreadablePhotosAreReported() = test {
        processor.failLoad = IOException("gone")
        val vm = viewModel()
        vm.onPhotoChosen(Uri.parse("content://media/9"))
        assertEquals(ProfileError.PhotoUnreadable, vm.state.value.error)
        assertNull(vm.state.value.studio)
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun theStudioStaysBusyWhileRendering() = test {
        val gate = CompletableDeferred<Unit>()
        processor.renderGate = gate
        val vm = viewModel()
        vm.onPhotoChosen(Uri.parse("content://media/1"))
        vm.onCropConfirmed()
        assertTrue(vm.state.value.busy)
        assertNotNull(vm.state.value.studio)
        gate.complete(Unit)
        assertFalse(vm.state.value.busy)
        assertNull(vm.state.value.studio)
    }

    @Test
    fun savingTrimsTheDraftAndFinishes() = test {
        val vm = viewModel()
        val done = async { vm.done.first() }
        vm.onNameChanged("  Ada Lovelace ")
        vm.onUsernameChanged("Ada")
        vm.onAboutChanged("  ")
        advanceTimeBy(ProfileSetupViewModel.CHECK_DEBOUNCE_MS + 1)
        vm.save()
        assertEquals(ProfileDraft("Ada Lovelace", "Ada", null), repository.saved.single().first)
        done.await()
        assertFalse(vm.state.value.busy)
    }

    @Test
    fun removingTheSavedPhotoIsSaved() = test {
        repository.profile = SelfProfile("Ada", null, null, "/data/avatar.webp")
        val vm = viewModel()
        vm.onRemovePhoto()
        assertFalse(vm.state.value.hasAvatar)
        vm.save()
        assertTrue(repository.saved.single().first.removeAvatar)
    }

    @Test
    fun aRaceForTheHandleIsShownAgainstTheField() = test {
        repository.saveFailures += UsernameTakenException()
        val vm = viewModel()
        vm.onNameChanged("Ada")
        vm.onUsernameChanged("ada")
        advanceTimeBy(ProfileSetupViewModel.CHECK_DEBOUNCE_MS + 1)
        vm.save()
        assertEquals(ProfileError.UsernameTaken, vm.state.value.error)
        assertEquals(UsernameStatus.Taken, vm.state.value.usernameStatus)
        assertFalse(vm.state.value.canSave)
    }

    @Test
    fun offlineSavesCanBeRetried() = test {
        repository.saveFailures += IOException("offline")
        val vm = viewModel()
        vm.onNameChanged("Ada")
        vm.save()
        assertEquals(ProfileError.Network, vm.state.value.error)
        vm.save()
        assertNull(vm.state.value.error)
        assertEquals(1, repository.saved.size)
    }
}
