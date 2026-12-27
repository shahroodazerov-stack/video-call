package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.MessageEntity
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageType
import com.aether.core.database.model.SystemEvent
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.sync.chat.ChecklistIds
import com.aether.core.sync.chat.OutgoingContent
import com.aether.core.sync.chat.SendOptions
import com.aether.core.sync.fanout.SenderKeyShareLedger
import java.time.Duration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Phase 119 — protocol suite for power messaging in groups, end to end over Sender Keys on a simulated relay:
 * chain rotation on kick and re-admission, CRDT checklist conflicts, disappearing-message purge and scheduled sends.
 * (Markdown/spoiler parsing is covered by `:feature:chat`'s `MarkdownParserTest`/`MarkdownEdgeCaseTest`.)
 */
@RunWith(RobolectricTestRunner::class)
class GroupProtocolSuiteTest {
    private val net = GroupNetwork()
    private val alice = net.device("alice")
    private val bob = net.device("bob")
    private val carol = net.device("carol")

    private suspend fun groupOfThree(): Ulid {
        net.connectAll()
        val id = alice.groups.createGroup(NewGroup("Ops", null, listOf(bob.userId, carol.userId)))
        net.deliverAll()
        return id
    }

    private suspend fun Device.texts(groupId: Ulid): List<String> =
        db.messageDao().observeLatest(groupId, 500).first().sortedBy { it.message.id }.mapNotNull { it.message.body }

    private fun Device.senderKeyEnvelopes() = sentFrames.map { it.send }.filter { it.type == EncryptedMessage.Type.SENDER_KEY }

    private suspend fun Device.keyId(groupId: Ulid) = requireNotNull(SenderKeyShareLedger(db.dbMetaDao(), net.clock).load(groupId)).keyId

    @Test
    fun `a kicked member who is re-added gets a fresh chain and never sees the gap`() = runBlocking<Unit> {
        val id = groupOfThree()
        alice.sendGroupText(id, "before")
        net.deliverAll()
        val first = alice.keyId(id)

        alice.groups.removeMember(id, carol.userId)
        net.deliverAll()
        alice.sendGroupText(id, "gap")
        net.deliverAll()
        val rotated = alice.keyId(id)
        assertNotEquals(first, rotated)

        alice.groups.addMembers(id, listOf(carol.userId))
        net.deliverAll()
        assertEquals(MemberStatus.ACTIVE, carol.db.groupDao().member(id, carol.userId)?.status)
        alice.sendGroupText(id, "welcome back")
        net.deliverAll()

        assertEquals(listOf("before", "gap", "welcome back"), bob.texts(id).filter { it in TEXTS })
        assertEquals(listOf("before", "welcome back"), carol.texts(id).filter { it in TEXTS })
        assertTrue(carol.failures().none { it.startsWith("DECRYPT_") })
    }

    @Test
    fun `a re-added member drops whoever left the group while they were out`() = runBlocking<Unit> {
        val id = groupOfThree()
        alice.groups.removeMember(id, carol.userId)
        net.deliverAll()
        alice.groups.removeMember(id, bob.userId)
        net.deliverAll()
        alice.groups.addMembers(id, listOf(carol.userId))
        net.deliverAll()

        assertEquals(setOf(alice.userId, carol.userId), carol.db.groupDao().activeMembers(id).map { it.userId }.toSet())
        assertEquals(listOf(alice.userId), carol.groups.recipients(id))
        carol.sendGroupText(id, "after")
        net.deliverAll()
        assertTrue(bob.texts(id).none { it == "after" })
        assertEquals(listOf("after"), alice.texts(id).filter { it == "after" })
    }

    private suspend fun Device.notices(groupId: Ulid): List<MessageEntity> = db.messageDao().observeLatest(groupId, 500).first()
        .map { it.message }.filter { it.type == MessageType.SYSTEM }.sortedBy { it.id }

    @Test
    fun `membership and info changes leave the same notices on every member, never unread`() = runBlocking<Unit> {
        val id = groupOfThree()
        assertEquals(listOf(SystemEvent.GROUP_CREATED), alice.notices(id).map { it.systemEvent })
        listOf(bob, carol).forEach { member ->
            val joined = member.notices(id).single()
            assertEquals(SystemEvent.MEMBERS_ADDED, joined.systemEvent)
            assertEquals(alice.userId, joined.senderUserId)
            assertEquals(member.userId, joined.systemArgs)
            assertEquals(0, member.db.chatDao().get(id)!!.unreadCount)
        }

        alice.groups.updateInfo(id, "Ops crew", null)
        alice.groups.setRole(id, bob.userId, GroupRole.ADMIN)
        net.deliverAll()
        bob.groups.removeMember(id, carol.userId)
        net.deliverAll()

        listOf(alice, bob).forEach { member ->
            val byEvent = member.notices(id).associateBy { it.systemEvent }
            assertEquals(member.name, 4, byEvent.size)
            val renamed = byEvent.getValue(SystemEvent.GROUP_RENAMED)
            val role = byEvent.getValue(SystemEvent.ROLE_CHANGED)
            val removed = byEvent.getValue(SystemEvent.MEMBERS_REMOVED)
            assertEquals("Ops crew", renamed.systemArgs)
            assertEquals(bob.userId, role.systemArgs)
            assertEquals(GroupRole.ADMIN.code.toLong(), role.systemValue)
            assertEquals(carol.userId, removed.systemArgs)
            val mine = listOf(member === alice, member === alice, member === bob)
            assertEquals(member.name, mine, listOf(renamed, role, removed).map { it.isOutgoing })
            assertEquals(member.name, 0, member.db.chatDao().get(id)!!.unreadCount)
        }
        // The removed member learns it too, from the one who removed them.
        assertEquals(bob.userId, carol.notices(id).last { it.systemEvent == SystemEvent.MEMBERS_REMOVED }.senderUserId)

        bob.groups.leave(id)
        net.deliverAll()
        assertEquals(bob.userId, alice.notices(id).single { it.systemEvent == SystemEvent.MEMBER_LEFT }.senderUserId)
        assertTrue(bob.notices(id).single { it.systemEvent == SystemEvent.MEMBER_LEFT }.isOutgoing)
    }

    @Test
    fun `concurrent checklist edits from three members converge on every replica`() = runBlocking<Unit> {
        val id = groupOfThree()
        val list = alice.messages.send(id, OutgoingContent.Checklist("Trip", listOf("tickets", "hotel", "visa"))).messageId
        net.deliverAll()
        val items = alice.db.checklistDao().replica(list).sortedBy { it.position }
        assertEquals(3, items.size)
        listOf(bob, carol).forEach { assertEquals(3, it.db.checklistDao().replica(list).size) }

        // Nobody sees anyone else's edit before acting: bob checks "tickets" while carol removes it, carol checks
        // "hotel" while alice unchecks it, and bob and carol each add an item.
        bob.messages.setChecklistItemChecked(id, list, items[0].id, true)
        carol.messages.removeChecklistItem(id, list, items[0].id)
        carol.messages.setChecklistItemChecked(id, list, items[1].id, true)
        alice.messages.setChecklistItemChecked(id, list, items[1].id, false)
        bob.messages.addChecklistItem(id, list, "adapter")
        // A tick later, so the outcome does not depend on which id lanes the random test users hash to (same-tick
        // adds are covered by the ChecklistIds test below).
        net.clock.advanceBy(CHECKLIST_TICK_MILLIS)
        carol.messages.addChecklistItem(id, list, "sunscreen")
        net.deliverAll()

        val states = listOf(alice, bob, carol).map { device ->
            device.db.checklistDao().replica(list).map { listOf(it.id, it.text, it.isChecked, it.isDeleted) }.toSet()
        }
        assertEquals(states[0], states[1])
        assertEquals(states[0], states[2])
        val live = alice.db.checklistDao().replica(list).filterNot { it.isDeleted }.map { it.text }.toSet()
        assertEquals(setOf("hotel", "visa", "adapter", "sunscreen"), live)
        // Removal is sticky against the concurrent check.
        assertTrue(alice.db.checklistDao().get(items[0].id)!!.isDeleted)
    }

    @Test
    fun `same-tick checklist adds by authors in different lanes get different wire ids`() = runBlocking<Unit> {
        val taken = mutableSetOf<Int>()
        val authors = generateSequence(1) { it + 1 }.map { "user-$it" }.distinctBy { Math.floorMod(it.hashCode(), 16) }.take(2).toList()
        val ids = authors.map { author -> ChecklistIds.nextWireId(0L, 100L, author) { it in taken } }
        assertNotEquals(ids[0], ids[1])
        // The same author adding twice in one tick steps forward in its own lane, keeping creation order.
        taken += ids[0]
        val again = ChecklistIds.nextWireId(0L, 100L, authors[0]) { it in taken }
        assertTrue(again > ids[0])
        assertEquals(0, (again - ids[0]) % 16)
        // Later ticks sort after earlier ones whatever the lane.
        assertTrue(ChecklistIds.nextWireId(0L, 10_000L, authors[1]) { false } > again)
    }

    @Test
    fun `an admin's disappearing timer reaches every member and a plain member's is refused`() = runBlocking<Unit> {
        val id = groupOfThree()
        val route = alice.addressing.route(id)
        assertTrue(alice.operations.setDisappearingTimer(id, 3_600L, route.recipients, route.groupId))
        net.deliverAll()
        listOf(alice, bob, carol).forEach { assertEquals(it.name, 3_600L, it.db.chatDao().get(id)!!.disappearingTimerSeconds) }

        // Members may not edit group info by default: a member's forged change is dropped everywhere else.
        val bobRoute = bob.addressing.route(id)
        assertTrue(bob.operations.setDisappearingTimer(id, 30L, bobRoute.recipients, bobRoute.groupId))
        net.deliverAll()
        listOf(alice, carol).forEach { assertEquals(it.name, 3_600L, it.db.chatDao().get(id)!!.disappearingTimerSeconds) }

        // Turning it off is a change like any other.
        assertTrue(alice.operations.setDisappearingTimer(id, null, route.recipients, route.groupId))
        net.deliverAll()
        listOf(alice, carol).forEach { assertNull(it.name, it.db.chatDao().get(id)!!.disappearingTimerSeconds) }

        // Each applied change left a notice naming its author; the refused one left none.
        listOf(alice, carol).forEach { member ->
            val notices = member.db.messageDao().observeLatest(id, limit = 50).first()
                .map { it.message }.filter { it.systemEvent == SystemEvent.DISAPPEARING_TIMER }.sortedBy { it.id }
            assertEquals(member.name, listOf<Long?>(3_600L, null), notices.map { it.systemValue })
            assertTrue(member.name, notices.all { it.senderUserId == alice.userId && it.isOutgoing == (member === alice) })
        }
    }

    @Test
    fun `disappearing group messages carry the timer and purge on a member after reading`() = runBlocking<Unit> {
        val id = groupOfThree()
        val route = alice.addressing.route(id)
        assertTrue(alice.operations.setDisappearingTimer(id, 30L, route.recipients, route.groupId))
        val sent = alice.messages.send(id, OutgoingContent.Text("burn after reading")).messageId
        net.deliverAll()
        assertEquals(30L, alice.db.messageDao().get(sent)!!.expireTimerSeconds)
        val received = bob.db.messageDao().observeLatest(id, 50).first().single { it.message.body == "burn after reading" }
        assertEquals(30L, received.message.expireTimerSeconds)

        bob.db.messageDao().startDisappearingTimers(id, net.now(), net.now())
        assertNotNull(bob.db.messageDao().get(received.message.id)!!.expiresAt)
        net.clock.advanceBy(Duration.ofSeconds(31).toMillis())
        assertTrue(bob.expirations.sweep() >= 1)

        assertFalse("burn after reading" in bob.texts(id))
        // carol has not read it, so her copy's timer has not started.
        assertTrue("burn after reading" in carol.texts(id))
        assertEquals(0, carol.expirations.sweep())
    }

    @Test
    fun `a scheduled group post stays local until due and then leaves as one sender-key envelope`() = runBlocking<Unit> {
        val id = groupOfThree()
        val before = alice.senderKeyEnvelopes().size
        val at = net.now().plus(Duration.ofHours(1))
        alice.messages.send(id, OutgoingContent.Text("standup reminder"), SendOptions(scheduleAt = at))
        net.deliverAll()
        assertEquals(before, alice.senderKeyEnvelopes().size)
        assertFalse("standup reminder" in bob.texts(id))
        assertEquals(0, alice.scheduled.releaseDue())

        net.clock.advanceBy(Duration.ofHours(1).toMillis())
        assertEquals(1, alice.scheduled.releaseDue())
        net.deliverAll()
        assertEquals(before + 1, alice.senderKeyEnvelopes().size)
        assertTrue("standup reminder" in bob.texts(id))
        assertTrue("standup reminder" in carol.texts(id))
    }

    @Test
    fun `a scheduled post is not delivered to someone removed before it fires`() = runBlocking<Unit> {
        val id = groupOfThree()
        alice.messages.send(id, OutgoingContent.Text("for members only"), SendOptions(scheduleAt = net.now().plusSeconds(60)))
        alice.groups.removeMember(id, carol.userId)
        net.deliverAll()

        net.clock.advanceBy(Duration.ofSeconds(60).toMillis())
        alice.scheduled.releaseDue()
        net.deliverAll()
        assertTrue("for members only" in bob.texts(id))
        assertFalse("for members only" in carol.texts(id))
    }

    private companion object {
        val TEXTS = setOf("before", "gap", "welcome back")
        const val CHECKLIST_TICK_MILLIS = 300L
    }
}
