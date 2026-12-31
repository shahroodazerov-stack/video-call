package com.aether.core.sync.groups

import com.aether.core.common.id.Ulid
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.mention
import com.aether.core.sync.chat.Mentions
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 112 — invite links, join approvals and `@everyone`. */
@RunWith(RobolectricTestRunner::class)
class GroupInvitesTest {
    private val net = GroupNetwork()
    private val alice = net.device("alice")
    private val bob = net.device("bob")
    private val carol = net.device("carol")
    private val dave = net.device("dave")

    private suspend fun newGroup(): Ulid {
        net.connectAll()
        val id = alice.groups.createGroup(NewGroup("Choir", null, listOf(bob.userId, carol.userId)))
        net.deliverAll()
        return id
    }

    @Test
    fun `invite codes round trip and malformed codes are rejected`() {
        val invite = GroupInvite(Ulid.parse("01J9Z3K4M5N6P7Q8R9S0T1V2W3"), "01J9Z3K4M5N6P7Q8R9S0T1V2W4", GroupInvite.newToken())
        assertEquals(invite, GroupInvite.parse(invite.uri))
        assertEquals(invite, GroupInvite.parse(invite.code))
        assertNull(GroupInvite.parse("aether://join/nope"))
        assertNull(GroupInvite.parse(invite.code + ".extra"))
        assertNull(GroupInvite.parse(invite.code.replaceAfterLast('.', "short")))
    }

    @Test
    fun `a valid link admits the requester who then reads the group`() = runBlocking<Unit> {
        val id = newGroup()
        val invite = alice.invites.resetLink(id)
        assertEquals(invite, alice.invites.observeInvite(id).first())
        assertNull(bob.invites.observeInvite(id).first())

        dave.invites.requestToJoin(GroupInvite.parse(invite.uri)!!)
        assertEquals(JoinState.REQUESTED, dave.invites.observeJoinState(id).first())
        net.deliverAll()
        listOf(alice, bob, carol, dave).forEach { assertEquals(MemberStatus.ACTIVE, it.db.groupDao().member(id, dave.userId)?.status) }
        assertEquals(JoinState.JOINED, dave.invites.observeJoinState(id).first())

        val msg = bob.sendGroupText(id, "welcome!")
        net.deliverAll()
        assertNotNull(dave.db.messageDao().get(msg))
        assertEquals(AdminAction.JOIN_APPROVED, alice.groups.observeAdminLog(id).first().first().action)
    }

    @Test
    fun `a removed member cannot walk back in with the link, only through approval`() = runBlocking<Unit> {
        val id = newGroup()
        val invite = alice.invites.resetLink(id)
        alice.groups.removeMember(id, carol.userId)
        net.deliverAll()

        carol.invites.requestToJoin(invite)
        net.deliverAll()
        assertEquals(MemberStatus.PENDING_APPROVAL, alice.db.groupDao().member(id, carol.userId)?.status)
        assertEquals(MemberStatus.REMOVED, carol.db.groupDao().member(id, carol.userId)?.status)

        alice.invites.decline(id, carol.userId)
        carol.invites.requestToJoin(invite)
        net.deliverAll()
        assertEquals(MemberStatus.PENDING_APPROVAL, alice.db.groupDao().member(id, carol.userId)?.status)

        alice.invites.approve(id, carol.userId)
        net.deliverAll()
        assertEquals(MemberStatus.ACTIVE, carol.db.groupDao().member(id, carol.userId)?.status)
    }

    @Test
    fun `a promoted admin shares the same invite link instead of having to reset it`() = runBlocking<Unit> {
        val id = newGroup()
        val invite = alice.invites.resetLink(id)
        net.deliverAll()

        alice.groups.setRole(id, bob.userId, GroupRole.ADMIN)
        net.deliverAll()

        assertEquals(invite.token, bob.invites.observeInvite(id).first()?.token)
    }

    @Test
    fun `who may add me to groups is respected, and an invite I used always works`() = runBlocking<Unit> {
        val tablet = net.device("dave-tablet", userId = dave.userId, deviceId = 2)
        dave.groupAdds = AudienceRule.MyContacts
        val id = newGroup()
        suspend fun aliceIsContact(value: Boolean) = dave.db.userDao().run { upsert(get(alice.userId)!!.copy(isContact = value)) }
        aliceIsContact(false)
        alice.groups.addMembers(id, listOf(dave.userId))
        net.deliverAll()
        listOf(alice, bob, carol, tablet).forEach { assertEquals(MemberStatus.LEFT, it.db.groupDao().member(id, dave.userId)?.status) }
        assertNull(dave.db.groupDao().get(id))

        tablet.invites.requestToJoin(alice.invites.resetLink(id))
        net.deliverAll()
        listOf(alice, bob, dave, tablet).forEach { assertEquals(MemberStatus.ACTIVE, it.db.groupDao().member(id, dave.userId)?.status) }

        aliceIsContact(true)
        val second = alice.groups.createGroup(NewGroup("Band", null, listOf(dave.userId)))
        net.deliverAll()
        assertEquals(MemberStatus.ACTIVE, dave.db.groupDao().member(second, dave.userId)?.status)
    }

    @Test
    fun `someone blocked cannot add me to a group`() = runBlocking<Unit> {
        newGroup() // dave now has a row for alice
        dave.db.userDao().setBlocked(alice.userId, true, dave.db.userDao().get(alice.userId)!!.updatedAt)
        val second = alice.groups.createGroup(NewGroup("Again", null, listOf(dave.userId)))
        net.deliverAll()
        assertNull(dave.db.groupDao().get(second))
        assertEquals(MemberStatus.LEFT, alice.db.groupDao().member(second, dave.userId)?.status)
    }

    @Test
    fun `a group with nobody else in it reaches my other devices`() = runBlocking<Unit> {
        val tablet = net.device("alice-tablet", userId = alice.userId, deviceId = 2)
        net.connectAll()
        val id = alice.groups.createGroup(NewGroup("Notes", null, emptyList()))
        net.deliverAll()
        assertEquals(GroupRole.OWNER, tablet.db.groupDao().member(id, alice.userId)?.role)
    }

    @Test
    fun `with approval on requests queue for every approver until one approves`() = runBlocking<Unit> {
        val id = newGroup()
        alice.groups.setRole(id, bob.userId, GroupRole.MODERATOR)
        alice.groups.setPolicy(id, GroupPolicyFlags.DEFAULT_PERMISSIONS, SlowMode.OFF, joinApproval = true)
        val invite = alice.invites.resetLink(id)
        net.deliverAll()

        dave.invites.requestToJoin(invite)
        net.deliverAll()
        assertEquals(listOf(dave.userId), alice.invites.observeJoinRequests(id).first().map { it.userId })
        assertEquals("dave", bob.invites.observeJoinRequests(id).first().single().displayName)
        assertNull(carol.db.groupDao().member(id, dave.userId))
        assertEquals(JoinState.REQUESTED, dave.invites.observeJoinState(id).first())

        bob.invites.approve(id, dave.userId)
        net.deliverAll()
        listOf(alice, bob, carol, dave).forEach { assertEquals(MemberStatus.ACTIVE, it.db.groupDao().member(id, dave.userId)?.status) }
        assertTrue(alice.invites.observeJoinRequests(id).first().isEmpty())
    }

    @Test
    fun `revoked and forged links are ignored`() = runBlocking<Unit> {
        val id = newGroup()
        val old = alice.invites.resetLink(id)
        alice.invites.revokeLink(id)
        dave.invites.requestToJoin(old)
        dave.invites.requestToJoin(GroupInvite(id, alice.userId, GroupInvite.newToken()))
        net.deliverAll()
        assertNull(alice.db.groupDao().member(id, dave.userId))
        assertNull(dave.db.groupDao().get(id))

        val fresh = alice.invites.resetLink(id)
        dave.invites.requestToJoin(old)
        net.deliverAll()
        assertNull(alice.db.groupDao().member(id, dave.userId))
        dave.invites.requestToJoin(fresh)
        net.deliverAll()
        assertEquals(MemberStatus.ACTIVE, alice.db.groupDao().member(id, dave.userId)?.status)
    }

    @Test
    fun `everyone mentions are honoured from admins only`() = runBlocking<Unit> {
        val id = newGroup()
        fun everyone(text: String) = content {
            this.text = text
            mentions += mention {
                start = 0
                length = "@everyone".length
            }
            mentions += mention {
                start = 10
                length = 4
                userId = Ulid.parse(bob.userId).toByteString()
            }
        }
        val fromAdmin = alice.sendGroupContent(id, everyone("@everyone @bob rehearsal at 7"))
        val fromMember = carol.sendGroupContent(id, everyone("@everyone @bob free pizza"))
        net.deliverAll()
        assertEquals(
            listOf(Mentions.EVERYONE, bob.userId),
            bob.db.messageDao().getWithRelations(fromAdmin)?.mentions?.sortedBy { it.start }?.map { it.userId },
        )
        assertEquals(listOf(bob.userId), bob.db.messageDao().getWithRelations(fromMember)?.mentions?.map { it.userId })
    }
}
