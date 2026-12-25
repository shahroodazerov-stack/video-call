package com.aether.core.sync.groups

import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.MessageType
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Phase 113 — communities with topic groups and a read-only announcement feed. */
@RunWith(RobolectricTestRunner::class)
class CommunityTest {
    private val net = GroupNetwork()
    private val alice = net.device("alice")
    private val bob = net.device("bob")
    private val carol = net.device("carol")

    @Test
    fun `members build the whole community from the group snapshots`() = runBlocking<Unit> {
        net.connectAll()
        val id = alice.communities.createCommunity(NewCommunity("Neighbours", "Block 7", listOf(bob.userId), listOf("General", "Events")))
        net.deliverAll()

        val mine = requireNotNull(alice.communities.observeCommunity(id).first())
        assertTrue(mine.isAdmin)
        assertEquals(listOf("General", "Events"), mine.topics.map { it.name })
        val theirs = requireNotNull(bob.communities.observeCommunity(id).first())
        assertEquals("Neighbours", theirs.community.name)
        assertEquals("Block 7", theirs.community.description)
        assertEquals(GroupRole.MEMBER, theirs.community.selfRole)
        assertEquals(mine.announcement?.id, theirs.announcement?.id)
        assertEquals(theirs.announcement?.id, theirs.community.announcementChatId)
        assertEquals(listOf("General", "Events"), theirs.topics.map { it.name })
        assertThrows(GroupException.PermissionDenied::class.java) { runBlocking { bob.communities.addTopic(id, "Bob's topic") } }
    }

    @Test
    fun `the announcement feed is read-only for members and topics grow with the community`() = runBlocking<Unit> {
        net.connectAll()
        val id = alice.communities.createCommunity(NewCommunity("Club", null, listOf(bob.userId), listOf("General")))
        net.deliverAll()
        val feed = requireNotNull(alice.communities.observeCommunity(id).first()?.announcement).id

        alice.sendGroupText(feed, "Meeting on Friday")
        bob.sendGroupText(feed, "spam")
        net.deliverAll()
        val posts = bob.db.messageDao().observeLatest(feed, 50).first().map { it.message }.filter { it.type != MessageType.SYSTEM }
        assertEquals(listOf("Meeting on Friday"), posts.map { it.body })

        val topic = alice.communities.addTopic(id, "Garden")
        assertEquals(listOf(carol.userId), alice.communities.addMembers(id, listOf(carol.userId)))
        net.deliverAll()
        assertEquals(MemberStatus.ACTIVE, bob.db.groupDao().member(topic, bob.userId)?.status)
        val carolView = requireNotNull(carol.communities.observeCommunity(id).first())
        assertEquals(setOf("General", "Garden"), carolView.topics.map { it.name }.toSet())
        assertEquals(feed, carolView.announcement?.id)
    }

    @Test
    fun `the owner leaves and a member takes over`() = runBlocking<Unit> {
        net.connectAll()
        val id = alice.communities.createCommunity(NewCommunity("Club", null, listOf(bob.userId), listOf("General")))
        net.deliverAll()
        alice.communities.leaveCommunity(id)
        net.deliverAll()
        assertEquals(null, alice.communities.observeCommunity(id).first())
        val theirs = requireNotNull(bob.communities.observeCommunity(id).first())
        assertTrue(theirs.isAdmin)
        assertEquals(setOf(bob.userId), theirs.memberIds)
        bob.communities.addTopic(id, "Without Alice")
    }
}
