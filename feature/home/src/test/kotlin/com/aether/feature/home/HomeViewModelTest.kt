package com.aether.feature.home

import androidx.lifecycle.SavedStateHandle
import com.aether.feature.home.data.ChatListActions
import com.aether.feature.home.data.HomeData
import com.aether.feature.home.data.HomeRepository
import com.aether.feature.home.model.ChatRowUi
import com.aether.feature.home.model.ChatSwipeAction
import com.aether.feature.home.model.FolderEditorUi
import com.aether.feature.home.model.FolderRule
import com.aether.feature.home.model.FolderUi
import com.aether.feature.home.model.HomeTab
import com.aether.feature.home.model.PeekMessageUi
import com.aether.feature.home.model.PreviewKind
import com.aether.feature.home.model.SwipeDetents
import com.aether.feature.home.model.VaultUi
import com.aether.feature.home.testing.HomeSamples
import com.aether.feature.home.vault.VaultAttempt
import com.aether.feature.home.vault.VaultChats
import com.aether.feature.home.vault.VaultGateway
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val data = MutableStateFlow<HomeData?>(null)
    private val folders = MutableStateFlow(listOf(FolderUi("f-work", "Work", "💼", FolderRule.Groups.bit, FolderRule.Muted.bit)))
    private val requests = mutableListOf<Pair<HomeTab, String?>>()
    private val saved = mutableListOf<FolderUi>()
    private val deleted = mutableListOf<String>()
    private val repository = object : HomeRepository {
        override fun observeArchived(): Flow<List<ChatRowUi>> = data.filterNotNull().map { it.rows }

        override fun observeRequests(): Flow<List<ChatRowUi>> = data.filterNotNull().map { it.rows }

        override fun observeHome(tab: HomeTab, vaultFolder: String?): Flow<HomeData> {
            requests += tab to vaultFolder
            return data.filterNotNull().map { d -> if (tab == HomeTab.Vault && vaultFolder == null) d.copy(rows = emptyList()) else d }
        }

        override fun observeFolders(): Flow<List<FolderUi>> = folders

        override suspend fun saveFolder(folder: FolderUi) {
            saved += folder
        }

        override suspend fun deleteFolder(id: String) {
            deleted += id
        }

        override suspend fun vaultFolderOf(profileId: String): String = "vault-of-$profileId"
    }

    private val applied = mutableListOf<Pair<String, ChatSwipeAction>>()
    private val peekRows = MutableStateFlow(
        listOf(PeekMessageUi("m1", "Ada", "Tea at five?", PreviewKind.Text, "14:50", outgoing = false)),
    )
    private val chatActions = object : ChatListActions {
        override suspend fun apply(chatId: String, action: ChatSwipeAction) {
            applied += chatId to action
        }

        override fun peek(chatId: String): Flow<List<PeekMessageUi>> = peekRows
    }

    private val vaulted = mutableListOf<String>()
    private val vaultChats = object : VaultChats {
        override suspend fun moveIn(chatIds: Collection<String>, vaultFolder: String): Int {
            vaulted += chatIds.map { "$vaultFolder+$it" }
            return chatIds.size
        }

        override suspend fun moveOut(chatId: String, vaultFolder: String): Boolean = vaulted.remove("$vaultFolder+$chatId")
    }

    private class FakeVault(var configured: Boolean, private val realPin: String = "2468") : VaultGateway {
        var locks = 0

        override suspend fun isConfigured() = configured

        override suspend fun create(pin: CharArray): VaultAttempt {
            configured = true
            return unlock(pin)
        }

        override suspend fun unlock(pin: CharArray): VaultAttempt {
            val ok = String(pin) == realPin
            pin.fill('0')
            return if (ok) VaultAttempt.Opened("real") else VaultAttempt.Refused(retryAfterMillis = 1_500)
        }

        override fun lock() {
            locks++
        }
    }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun rows() = HomeData(listOf(HomeSamples.ada, HomeSamples.grace, HomeSamples.design), emptyList(), 2, 15)

    @Test
    fun `pinned chats are split out and the list follows the repository`() = runTest(dispatcher) {
        val vm = HomeViewModel(repository, chatActions, FakeVault(true), SavedStateHandle(), vaultChats)
        backgroundScope.launch { vm.state.collect {} }
        assertTrue(vm.state.value.loading)
        assertFalse(vm.state.value.isEmpty)

        data.value = rows()
        assertEquals(listOf("c-ada", "c-design"), vm.state.value.pinned.map { it.id })
        assertEquals(listOf("c-grace"), vm.state.value.chats.map { it.id })
        assertEquals(2, vm.state.value.archivedCount)
        assertEquals(15, vm.state.value.totalUnread)
        assertEquals(listOf("Work"), vm.state.value.folders.map { it.name })

        data.value = HomeData(emptyList(), emptyList(), 0, 0)
        assertTrue(vm.state.value.isEmpty)
    }

    @Test
    fun `the selected tab drives the query and survives process death`() = runTest(dispatcher) {
        data.value = rows()
        val handle = SavedStateHandle()
        val vm = HomeViewModel(repository, chatActions, FakeVault(true), handle, vaultChats)
        backgroundScope.launch { vm.state.collect {} }
        vm.selectTab(HomeTab.Folder("f-work"))
        assertEquals(HomeTab.Folder("f-work"), vm.state.value.tab)
        assertEquals(HomeTab.Folder("f-work") to null, requests.last())
        assertEquals(0, vm.state.value.archivedCount, "archive link only on All")

        val restoredHandle = SavedStateHandle(mapOf("home.tab" to handle.get<String>("home.tab")))
        val restored = HomeViewModel(repository, chatActions, FakeVault(true), restoredHandle, vaultChats)
        backgroundScope.launch { restored.state.collect {} }
        assertEquals(HomeTab.Folder("f-work"), restored.state.value.tab)
    }

    @Test
    fun `the vault is gated, opens only its profile's folder and locks when left`() = runTest(dispatcher) {
        data.value = rows()
        val vault = FakeVault(configured = true)
        val vm = HomeViewModel(repository, chatActions, vault, SavedStateHandle(), vaultChats)
        backgroundScope.launch { vm.state.collect {} }

        vm.selectTab(HomeTab.Vault)
        assertTrue(vm.state.value.showsVaultGate)
        assertTrue(vm.state.value.pinned.isEmpty() && vm.state.value.chats.isEmpty())

        vm.submitVaultPin("12")
        assertEquals(VaultUi.Locked(), vm.state.value.vault, "too short, ignored")
        vm.submitVaultPin("1111")
        assertEquals(VaultUi.Locked(error = true, retryAfterSeconds = 2), vm.state.value.vault)

        vm.submitVaultPin("2468")
        assertEquals(VaultUi.Unlocked, vm.state.value.vault)
        assertEquals(HomeTab.Vault to "vault-of-real", requests.last())
        assertEquals(3, vm.state.value.pinned.size + vm.state.value.chats.size)

        vm.selectTab(HomeTab.All)
        assertEquals(1, vault.locks)
        vm.selectTab(HomeTab.Vault)
        assertTrue(vm.state.value.showsVaultGate)
        assertEquals(HomeTab.Vault to null, requests.last())
    }

    @Test
    fun `an open vault takes chats in through the picker and gives them back from the peek`() = runTest(dispatcher) {
        data.value = rows()
        val vm = HomeViewModel(repository, chatActions, FakeVault(true), SavedStateHandle(), vaultChats)
        backgroundScope.launch { vm.state.collect {} }

        vm.openVaultPicker()
        assertEquals(null, vm.state.value.vaultPicker, "no picker while the vault is locked")
        vm.selectTab(HomeTab.Vault)
        vm.submitVaultPin("2468")
        vm.openVaultPicker()
        assertEquals(3, vm.state.value.vaultPicker?.size)
        vm.moveToVault(listOf(HomeSamples.ada.id))
        assertEquals(null, vm.state.value.vaultPicker)
        assertEquals(listOf("vault-of-real+${HomeSamples.ada.id}"), vaulted)

        vm.peek(HomeSamples.ada.id)
        assertTrue(vm.state.value.peek?.inVault == true)
        vm.removeFromVault(HomeSamples.ada.id)
        assertTrue(vaulted.isEmpty())
        assertEquals(null, vm.state.value.peek)

        vm.openVaultPicker()
        vm.lockVault()
        assertEquals(null, vm.state.value.vaultPicker)
    }

    @Test
    fun `first use creates the vault`() = runTest(dispatcher) {
        data.value = rows()
        val vault = FakeVault(configured = false)
        val vm = HomeViewModel(repository, chatActions, vault, SavedStateHandle(), vaultChats)
        backgroundScope.launch { vm.state.collect {} }
        vm.selectTab(HomeTab.Vault)
        assertEquals(VaultUi.NotConfigured, vm.state.value.vault)
        vm.submitVaultPin("2468")
        assertTrue(vault.configured)
        assertEquals(VaultUi.Unlocked, vm.state.value.vault)
        vm.lockVault()
        assertEquals(VaultUi.Locked(), vm.state.value.vault)
    }

    @Test
    fun `folders are created, edited and deleted through the editor`() = runTest(dispatcher) {
        data.value = rows()
        val vm = HomeViewModel(repository, chatActions, FakeVault(true), SavedStateHandle(), vaultChats)
        backgroundScope.launch { vm.state.collect {} }

        vm.newFolder()
        assertEquals(FolderEditorUi(id = null), vm.state.value.editor)
        vm.saveFolder()
        assertTrue(saved.isEmpty(), "a folder needs a name and a rule")
        vm.updateEditor(FolderEditorUi(null, "Friends", "", persistentListOf(FolderRule.Contacts), persistentListOf(FolderRule.Muted)))
        vm.saveFolder()
        assertNull(vm.state.value.editor)
        assertEquals(FolderUi("", "Friends", "", FolderRule.Contacts.bit, FolderRule.Muted.bit), saved.single())

        vm.selectTab(HomeTab.Folder("f-work"))
        vm.editFolder("f-work")
        val editing = vm.state.value.editor!!
        assertEquals(listOf(FolderRule.Groups), editing.include)
        assertEquals(listOf(FolderRule.Muted), editing.exclude)
        vm.deleteFolder()
        assertEquals(listOf("f-work"), deleted)
        assertEquals(HomeTab.All, vm.state.value.tab)
    }

    @Test
    fun `swipes are applied and quick peek reads the chat's last messages`() = runTest(dispatcher) {
        data.value = rows()
        val vm = HomeViewModel(repository, chatActions, FakeVault(true), SavedStateHandle(), vaultChats)
        backgroundScope.launch { vm.state.collect {} }
        vm.swipe("c-ada", ChatSwipeAction.ToggleArchive)
        assertEquals(listOf("c-ada" to ChatSwipeAction.ToggleArchive), applied)

        vm.peek("c-ada")
        val peek = vm.state.value.peek!!
        assertEquals("Ada Lovelace", peek.title)
        assertEquals(listOf("Tea at five?"), peek.messages.map { it.text })
        peekRows.value = peekRows.value + PeekMessageUi("m2", null, "On my way", PreviewKind.Text, "14:51", outgoing = true)
        assertEquals(2, vm.state.value.peek!!.messages.size)
        vm.closePeek()
        assertNull(vm.state.value.peek)
        vm.peek("missing")
        assertNull(vm.state.value.peek)
    }

    @Test
    fun `swipe detents map distance to actions`() {
        assertEquals(0, SwipeDetents.level(30f, 100f))
        assertEquals(1, SwipeDetents.level(100f, 100f))
        assertEquals(2, SwipeDetents.level(260f, 100f))
        assertEquals(-1, SwipeDetents.level(-150f, 100f))
        assertEquals(-2, SwipeDetents.level(-999f, 100f))
        assertEquals(0, SwipeDetents.level(500f, 0f))
        assertEquals(ChatSwipeAction.ToggleRead, SwipeDetents.actionAt(1))
        assertEquals(ChatSwipeAction.TogglePin, SwipeDetents.actionAt(2))
        assertEquals(ChatSwipeAction.ToggleMute, SwipeDetents.actionAt(-1))
        assertEquals(ChatSwipeAction.ToggleArchive, SwipeDetents.actionAt(-2))
        assertNull(SwipeDetents.actionAt(0))
    }

    @Test
    fun `a rule is included or excluded, never both`() {
        val editor = FolderEditorUi(id = null, name = "x")
            .toggleInclude(FolderRule.Groups)
            .toggleExclude(FolderRule.Groups)
            .toggleExclude(FolderRule.Archived)
        assertEquals(emptyList<FolderRule>(), editor.include)
        assertEquals(listOf(FolderRule.Groups), editor.exclude)
        assertFalse(editor.canSave)
        val back = editor.toggleInclude(FolderRule.Groups).toggleInclude(FolderRule.Contacts)
        assertEquals(listOf(FolderRule.Contacts, FolderRule.Groups), back.include)
        assertTrue(back.exclude.isEmpty())
        assertTrue(back.canSave)
        assertEquals(FolderRule.Contacts.bit or FolderRule.Groups.bit, FolderRule.mask(back.include))
        assertEquals(back.include, FolderRule.of(FolderRule.mask(back.include)))
    }
}
