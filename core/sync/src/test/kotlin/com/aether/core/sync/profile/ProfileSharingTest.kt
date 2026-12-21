package com.aether.core.sync.profile

import com.aether.core.common.id.Ulid
import com.aether.core.crypto.keystore.InMemorySecureBlobStore
import com.aether.core.database.entity.ChatEntity
import com.aether.core.database.entity.GroupEntity
import com.aether.core.database.entity.GroupMemberEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.GroupRole
import com.aether.core.database.model.MemberStatus
import com.aether.core.database.model.OutboxKind
import com.aether.core.database.prefs.AudienceRule
import com.aether.core.database.prefs.AudienceSetting
import com.aether.core.database.prefs.PrivacyPreferences
import com.aether.core.database.prefs.PrivacySetting
import com.aether.core.proto.WireIds.toByteString
import com.aether.core.proto.wire.Content
import com.aether.core.proto.wire.EncryptedMessage
import com.aether.core.proto.wire.content
import com.aether.core.proto.wire.mediaAttachment
import com.aether.core.proto.wire.profileCard
import com.aether.core.sync.inbound.Opened
import com.aether.core.sync.outbox.OutboxPayload
import com.aether.core.sync.stories.StoryMediaPointer
import com.aether.core.sync.stories.StoryMediaTransfer
import com.aether.core.sync.testing.ChatHarness
import com.aether.core.sync.testing.Fixtures
import com.google.protobuf.ByteString
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** End-to-end encrypted profiles: our card goes to each contact once per version; theirs updates their row. */
@RunWith(RobolectricTestRunner::class)
class ProfileSharingTest {
    private val h = ChatHarness()
    private val dir: File = Files.createTempDirectory("avatars").toFile()
    private val downloads = mutableListOf<String>()
    private val uploads = mutableListOf<File>()
    private val transfer = object : StoryMediaTransfer {
        override suspend fun upload(file: File): StoryMediaPointer {
            uploads += file
            return StoryMediaPointer(RENEWED, ByteArray(32) { 5 }, file.length(), ByteArray(32) { 2 })
        }

        override suspend fun download(pointer: StoryMediaPointer, target: File) {
            downloads += pointer.mediaId
            target.writeBytes(byteArrayOf(1, 2, 3))
        }
    }
    private val blobs = InMemorySecureBlobStore()
    private val privacy = MutableStateFlow(PrivacyPreferences())
    private val sharing = ProfileSharing(
        h.transactions,
        h.db.userDao(),
        h.outbox,
        blobs,
        transfer,
        dir,
        { Fixtures.SELF },
        h.clock,
        h.dispatchers,
        privacy,
    )
    private val users = h.db.userDao()

    @After
    fun tearDown() {
        h.close()
        dir.deleteRecursively()
    }

    private suspend fun profileCards(): List<Pair<List<String>, Content>> =
        h.db.outboxDao().ready(Instant.parse("9999-01-01T00:00:00Z"), Int.MAX_VALUE)
            .filter { it.kind == OutboxKind.PROFILE }
            .map { row ->
                val payload = OutboxPayload.decode(row.payload.toByteArray()) as OutboxPayload.Envelope
                payload.recipients to Content.parseFrom(payload.content)
            }

    private fun fromPeer(card: com.aether.core.proto.wire.ProfileCard, sender: String = Fixtures.PEER) =
        Opened.Decrypted(EncryptedMessage.getDefaultInstance(), sender, 1, content { profile = card })

    @Test
    fun ourProfileGoesToEachContactOncePerVersion(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        assertEquals("no profile saved yet", 0, sharing.shareNow())
        val me = users.get(Fixtures.SELF)!!
        users.upsert(me.copy(displayName = "Ada", about = "Hi", profileVersion = 10))

        assertEquals(1, sharing.shareNow())
        val (recipients, content) = profileCards().single()
        assertEquals(listOf(Fixtures.PEER), recipients)
        assertEquals("Ada", content.profile.displayName)
        assertEquals("Hi", content.profile.about)
        assertEquals(10L, content.profile.version)
        assertFalse("no photo", content.profile.hasAvatar())
        assertEquals("already has it", 0, sharing.shareNow())

        users.upsert(users.get(Fixtures.SELF)!!.copy(displayName = "Ada L.", profileVersion = 11))
        assertEquals("an edit goes out again", 1, sharing.shareNow())
    }

    @Test
    fun theirNameReplacesAnUnnamedContactButNotAnAddressBookName(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        // Seeded with their id as the shown name: nobody named them.
        assertTrue(sharing.applyInbound(fromPeer(profileCard { displayName = "Bob"; about = "Builder"; version = 5 }))!!)
        var bob = users.get(Fixtures.PEER)!!
        assertEquals("Bob", bob.displayName)
        assertEquals("Bob", bob.profileName)
        assertEquals("Builder", bob.about)

        sharing.applyInbound(fromPeer(profileCard { displayName = "Robert"; version = 4 }))
        assertEquals("an older card is ignored", "Bob", users.get(Fixtures.PEER)!!.displayName)

        sharing.applyInbound(fromPeer(profileCard { displayName = "Robert"; version = 6 }))
        assertEquals("following their profile", "Robert", users.get(Fixtures.PEER)!!.displayName)

        users.upsert(users.get(Fixtures.PEER)!!.copy(displayName = "Uncle Bob"))
        sharing.applyInbound(fromPeer(profileCard { displayName = "Rob"; version = 7 }))
        bob = users.get(Fixtures.PEER)!!
        assertEquals("the address-book name stays", "Uncle Bob", bob.displayName)
        assertEquals("Rob", bob.profileName)
    }

    @Test
    fun theirPhotoIsDownloadedAndRemovedWithTheirProfile(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        val media = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZM")
        val card = profileCard {
            displayName = "Bob"
            version = 5
            avatar = mediaAttachment {
                mediaId = media.toByteString()
                mediaKey = ByteString.copyFrom(ByteArray(32) { 7 })
                size = 3
            }
        }
        sharing.applyInbound(fromPeer(card))
        val path = users.get(Fixtures.PEER)!!.avatarLocalPath!!
        assertTrue(File(path).isFile)
        assertEquals(listOf(media.toString()), downloads)

        sharing.applyInbound(fromPeer(card.toBuilder().setVersion(6).build()))
        assertEquals("an unchanged photo is not fetched again", 1, downloads.size)

        sharing.applyInbound(fromPeer(profileCard { displayName = "Bob"; version = 7 }))
        assertNull(users.get(Fixtures.PEER)!!.avatarLocalPath)
        assertFalse("the old file is deleted", File(path).exists())
    }

    @Test
    fun unknownSendersAndBlockedUsersChangeNothing(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        assertFalse(sharing.applyInbound(fromPeer(profileCard { displayName = "X"; version = 1 }, sender = "01HZZZZZZZZZZZZZZZZZZZZZZQ"))!!)
        users.upsert(users.get(Fixtures.PEER)!!.copy(isBlocked = true))
        sharing.applyInbound(fromPeer(profileCard { displayName = "Spam"; version = 1 }))
        assertEquals(Fixtures.PEER, users.get(Fixtures.PEER)!!.displayName)
        val text = Opened.Decrypted(EncryptedMessage.getDefaultInstance(), Fixtures.PEER, 1, content { text = "hi" })
        assertNull("other content is not ours", sharing.applyInbound(text))
    }

    @Test
    fun ourPhotoTravelsWithTheCard(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        val media = "01HZZZZZZZZZZZZZZZZZZZZZZM"
        sharing.setAvatar(AvatarPointer(media, ByteArray(32) { 9 }, ByteArray(32) { 1 }))
        val avatarFile = File(dir, "self.webp").apply { writeBytes(ByteArray(10)) }
        val me: UserEntity = users.get(Fixtures.SELF)!!
        users.upsert(me.copy(displayName = "Ada", avatarLocalPath = avatarFile.absolutePath, profileVersion = 3))
        sharing.shareNow()
        val avatar = profileCards().single().second.profile.avatar
        assertEquals(media, Ulid.fromBytes(avatar.mediaId.toByteArray()).toString())
        assertEquals(10L, avatar.size)
        assertTrue(avatar.mediaKey.toByteArray().all { it == 9.toByte() })
    }

    @Test
    fun anOldPhotoIsUploadedAgainBeforeTheServerExpiresIt(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        sharing.setAvatar(AvatarPointer("01HZZZZZZZZZZZZZZZZZZZZZZM", ByteArray(32) { 9 }, ByteArray(32) { 1 }))
        val avatarFile = File(dir, "self.webp").apply { writeBytes(ByteArray(10)) }
        val me: UserEntity = users.get(Fixtures.SELF)!!
        users.upsert(me.copy(displayName = "Ada", avatarLocalPath = avatarFile.absolutePath, profileVersion = 3))

        h.clock.advanceBy(ProfileSharing.AVATAR_REFRESH_MILLIS - 1)
        sharing.shareNow()
        assertTrue("still fresh: no upload", uploads.isEmpty())

        users.upsert(users.get(Fixtures.SELF)!!.copy(profileVersion = 4))
        h.clock.advanceBy(1)
        sharing.shareNow()
        assertEquals(listOf(avatarFile), uploads)
        val avatar = profileCards().last().second.profile.avatar
        assertEquals(RENEWED, Ulid.fromBytes(avatar.mediaId.toByteArray()).toString())
        assertTrue(avatar.mediaKey.toByteArray().all { it == 5.toByte() })

        users.upsert(users.get(Fixtures.SELF)!!.copy(profileVersion = 5))
        sharing.shareNow()
        assertEquals("the renewed upload is remembered", 1, uploads.size)
        assertEquals(RENEWED, Ulid.fromBytes(profileCards().last().second.profile.avatar.mediaId.toByteArray()).toString())
    }

    private fun rules(photo: AudienceRule, bio: AudienceRule) = PrivacyPreferences(
        audiences = PrivacyPreferences.DEFAULT_AUDIENCES +
            mapOf(PrivacySetting.ProfilePhoto to AudienceSetting(photo), PrivacySetting.Bio to AudienceSetting(bio)),
    )

    private suspend fun seedGroup(members: List<String>, announcement: Boolean = false): Ulid {
        val id = h.fx.ulids.next()
        val at = h.fx.now()
        h.db.groupDao().create(
            ChatEntity(id = id, type = ChatType.GROUP, title = "Team", createdAt = at, updatedAt = at),
            GroupEntity(
                id = id,
                chatId = id,
                name = "Team",
                createdBy = Fixtures.SELF,
                isAnnouncement = announcement,
                createdAt = at,
                updatedAt = at,
            ),
            (members + Fixtures.SELF).map { GroupMemberEntity(id, it, GroupRole.MEMBER, MemberStatus.ACTIVE, joinedAt = at) },
        )
        return id
    }

    private suspend fun seedProfileWithPhoto() {
        sharing.setAvatar(AvatarPointer("01HZZZZZZZZZZZZZZZZZZZZZZM", ByteArray(32) { 9 }, ByteArray(32) { 1 }))
        val avatarFile = File(dir, "self.webp").apply { writeBytes(ByteArray(10)) }
        val me = users.get(Fixtures.SELF)!!
        users.upsert(
            me.copy(isSelf = true, displayName = "Ada", about = "Hi", avatarLocalPath = avatarFile.absolutePath, profileVersion = 3),
        )
    }

    @Test
    fun photoAndAboutFollowThePrivacyCenter(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        users.upsert(h.fx.user(STRANGER).copy(isContact = false))
        seedGroup(listOf(STRANGER))
        seedProfileWithPhoto()
        privacy.value = rules(photo = AudienceRule.MyContacts, bio = AudienceRule.Nobody)

        assertEquals(2, sharing.shareNow())
        val cards = profileCards().associate { (recipients, content) -> recipients.single() to content.profile }
        assertTrue("a contact sees the photo", cards.getValue(Fixtures.PEER).hasAvatar())
        assertFalse("a group member who is not a contact does not", cards.getValue(STRANGER).hasAvatar())
        assertTrue("nobody sees the about", cards.values.all { it.about.isEmpty() && it.displayName == "Ada" })
    }

    @Test
    fun fellowGroupMembersGetOurProfileButNotAnnouncementFeedMembers(): Unit = runBlocking {
        users.upsertAll(
            listOf(h.fx.user(Fixtures.SELF).copy(isSelf = true), h.fx.user(STRANGER).copy(isContact = false), h.fx.user(LURKER)),
        )
        seedGroup(listOf(STRANGER))
        seedGroup(listOf(LURKER), announcement = true)
        users.upsert(users.get(Fixtures.SELF)!!.copy(displayName = "Ada", profileVersion = 3))

        assertEquals(1, sharing.shareNow())
        assertEquals(listOf(STRANGER), profileCards().single().first)

        // Their card makes the unnamed group member show their name.
        sharing.applyInbound(fromPeer(profileCard { displayName = "Sam"; version = 1 }, sender = STRANGER))
        assertEquals("Sam", users.get(STRANGER)!!.displayName)
    }

    @Test
    fun changingWhoSeesThePhotoSharesTheProfileAgain(): Unit = runBlocking {
        h.fx.seedChat(h.db)
        seedProfileWithPhoto()
        val job = sharing.start(this)
        try {
            withTimeout(5_000) { while (blobs.read("profile.audience.v1") == null) delay(10) }
            assertEquals("the first rules seen are only recorded", 3L, users.get(Fixtures.SELF)!!.profileVersion)
            h.clock.advanceBy(1_000)
            privacy.value = rules(photo = AudienceRule.Nobody, bio = AudienceRule.Everyone)
            withTimeout(5_000) { while (users.get(Fixtures.SELF)!!.profileVersion == 3L) delay(10) }
            assertTrue(users.get(Fixtures.SELF)!!.profileVersion > 3L)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun audienceKeyChangesWithTheRulesOnly() {
        val base = ProfileSharing.audienceKey(PrivacyPreferences())
        assertEquals(base, ProfileSharing.audienceKey(PrivacyPreferences(silenceUnknownCallers = true)))
        assertFalse(base == ProfileSharing.audienceKey(rules(AudienceRule.MyContacts, AudienceRule.Everyone)))
    }

    private companion object {
        const val RENEWED = "01HZZZZZZZZZZZZZZZZZZZZZZR"
        const val STRANGER = "01HZZZZZZZZZZZZZZZZZZZZZZS"
        const val LURKER = "01HZZZZZZZZZZZZZZZZZZZZZZT"
    }
}
