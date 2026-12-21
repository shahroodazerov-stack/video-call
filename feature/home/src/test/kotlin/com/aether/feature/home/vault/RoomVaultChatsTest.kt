package com.aether.feature.home.vault

import android.content.Context
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.common.time.FakeClock
import com.aether.core.database.AetherDatabase
import com.aether.core.database.AetherDatabaseBuilder
import com.aether.core.database.RoomTransactionRunner
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.ChatFolderEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.sync.crdt.HybridLogicalClock
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Hiding chats in a vault profile: locked, filed in that profile's folder, and out of every regular list. */
@RunWith(RobolectricTestRunner::class)
class RoomVaultChatsTest {
    private val clock = FakeClock(Instant.parse("2026-12-21T10:00:00Z").toEpochMilli())
    private val db: AetherDatabase = AetherDatabaseBuilder.build(
        ApplicationProvider.getApplicationContext<Context>(),
        FrameworkSQLiteOpenHelperFactory(),
        name = null,
        clock = clock,
    ) { allowMainThreadQueries() }
    private val vault = RoomVaultChats(
        db.chatDao(),
        db.folderDao(),
        HybridLogicalClock(clock),
        RoomTransactionRunner(db),
        SingleAetherDispatchers(Dispatchers.Unconfined),
    )
    private val now = Instant.ofEpochMilli(clock.nowMillis())
    private val ada = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KD")
    private val grace = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KE")
    private val real = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KF")
    private val decoy = Ulid.parse("01HZY3J5X0T3V9G6M2Q8R4C7KG")

    @After
    fun tearDown() = db.close()

    private suspend fun seed() {
        db.userDao().upsertAll(
            listOf("ada", "grace").map { UserEntity(id = it, displayName = it, isContact = true, createdAt = now, updatedAt = now) },
        )
        db.chatDao().insert(ChatEntity(id = ada, type = ChatType.DIRECT, peerUserId = "ada", createdAt = now, updatedAt = now))
        db.chatDao().insert(ChatEntity(id = grace, type = ChatType.DIRECT, peerUserId = "grace", createdAt = now, updatedAt = now))
        listOf(real, decoy).forEach {
            db.folderDao().upsert(ChatFolderEntity(id = it, name = "", position = -1, isSystem = true, createdAt = now, updatedAt = now))
        }
    }

    private suspend fun visible() = db.chatDao().observeChatList(archived = false, includeLocked = false).first().map { it.chat.id }

    private suspend fun inVault(folder: Ulid) = db.chatDao().observeVaultOf(folder).first().map { it.chat.id }

    @Test
    fun `moved chats leave the regular list and only show in their own profile`() = runBlocking<Unit> {
        seed()
        assertEquals(1, vault.moveIn(listOf(ada.toString(), "not-a-ulid"), real.toString()))

        assertEquals(listOf(grace), visible())
        assertEquals(listOf(ada), inVault(real))
        assertTrue(inVault(decoy).isEmpty())
        assertEquals(listOf(ada), db.chatDao().lockedIds())
    }

    @Test
    fun `a chat comes back out only through the profile that holds it`() = runBlocking<Unit> {
        seed()
        vault.moveIn(listOf(ada.toString()), real.toString())

        assertFalse(vault.moveOut(ada.toString(), decoy.toString()))
        assertEquals(listOf(ada), inVault(real))

        assertTrue(vault.moveOut(ada.toString(), real.toString()))
        assertTrue(inVault(real).isEmpty())
        assertEquals(setOf(ada, grace), visible().toSet())
    }
}
