package com.aether.feature.stories.viewer

import com.aether.core.common.id.Ulid
import com.aether.core.database.entity.StoryEntity
import com.aether.core.database.entity.StoryViewEntity
import com.aether.core.database.entity.UserEntity
import com.aether.core.database.model.StoryAudience
import com.aether.core.database.model.StoryMediaType
import com.aether.core.database.relation.StoryWithViews
import com.aether.core.sync.stories.StoryStyle
import com.aether.feature.stories.common.StoryFont
import com.aether.feature.stories.common.StoryGradient
import com.aether.feature.stories.testing.StorySamples
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StoryPlaybackTest {
    private val now = Instant.parse("2026-12-18T10:00:00Z")

    private fun story(
        index: Int,
        type: StoryMediaType = StoryMediaType.TEXT_CARD,
        seen: Boolean = false,
        outgoing: Boolean = false,
        block: (StoryEntity) -> StoryEntity = { it },
    ) =
        StoryWithViews(
            block(
                StoryEntity(
                    id = Ulid.parse(StorySamples.storyId(index)),
                    authorUserId = StorySamples.userId(0),
                    isOutgoing = outgoing,
                    mediaType = type,
                    body = "story $index",
                    audience = StoryAudience.ALL_CONTACTS,
                    createdAt = now.minus(Duration.ofMinutes(90)),
                    expiresAt = now.plus(Duration.ofHours(22)),
                    seenAt = if (seen) now else null,
                ),
            ),
            emptyList(),
        )

    @Test
    fun startsAtTheRequestedStoryElseTheFirstUnseenElseTheFirst() {
        val list = listOf(story(0, seen = true), story(1), story(2))
        assertEquals(2, StoryPlayback.startIndex(list, StorySamples.storyId(2)))
        assertEquals(1, StoryPlayback.startIndex(list, null))
        assertEquals(1, StoryPlayback.startIndex(list, "unknown"))
        assertEquals(0, StoryPlayback.startIndex(list.map { story(0, seen = true) }, null))
        assertEquals(0, StoryPlayback.startIndex(listOf(story(0, outgoing = true), story(1, outgoing = true)), null))
    }

    @Test
    fun finishingTheLastStoryMovesToTheNextAuthorOrCloses() {
        val order = listOf("a", "b", "c")
        assertEquals(StoryPlayback.Step.Show(2), StoryPlayback.next(1, 3, order, "a"))
        assertEquals(StoryPlayback.Step.NextAuthor("b"), StoryPlayback.next(2, 3, order, "a"))
        assertEquals(StoryPlayback.Step.NextAuthor(null), StoryPlayback.next(0, 1, order, "c"))
        assertEquals(StoryPlayback.Step.NextAuthor(null), StoryPlayback.next(0, 1, order, "gone"))
        assertEquals(StoryPlayback.Step.Show(0), StoryPlayback.previous(0))
        assertEquals(StoryPlayback.Step.Show(1), StoryPlayback.previous(2))
    }

    @Test
    fun videosPlayTheirLengthCappedAtThirtySeconds() {
        assertEquals(StoryPlayback.PHOTO_MILLIS, StoryPlayback.durationOf(StoryMediaType.IMAGE, null))
        assertEquals(StoryPlayback.TEXT_MILLIS, StoryPlayback.durationOf(StoryMediaType.TEXT_CARD, 90_000))
        assertEquals(12_000L, StoryPlayback.durationOf(StoryMediaType.VIDEO, 12_000))
        assertEquals(StoryPlayback.MAX_VIDEO_MILLIS, StoryPlayback.durationOf(StoryMediaType.VIDEO, 95_000))
        assertEquals(1_000L, StoryPlayback.durationOf(StoryMediaType.VIDEO, 10))
    }

    @Test
    fun slidesPreferTheFullFileThenThePreviewAndDecodeTheirStyle() {
        val dir = Files.createTempDirectory("story").toFile()
        val preview = File(dir, "p.webp").apply { writeBytes(byteArrayOf(1)) }
        val full = File(dir, "f.webp")
        val spec = StoryGradient.Pomegranate.style(StoryFont.Serif).encode()
        val item = story(3, StoryMediaType.IMAGE) { it.copy(previewLocalPath = preview.path, localPath = full.path, styleSpec = spec) }

        val previewOnly = StoryPlayback.slide(item, now)
        assertEquals(SlideKind.Image, previewOnly.kind)
        assertEquals(preview.path, previewOnly.imagePath)
        assertTrue(previewOnly.isPreview)
        assertEquals(90L, previewOnly.minutesAgo)
        assertEquals(StoryFont.Serif, previewOnly.style.font)

        full.writeBytes(byteArrayOf(2))
        val complete = StoryPlayback.slide(item, now)
        assertEquals(full.path, complete.imagePath)
        assertFalse(complete.isPreview)
        dir.deleteRecursively()

        val missing = StoryPlayback.slide(item, now)
        assertNull(missing.imagePath)
        assertFalse(missing.ready)
        assertTrue(StoryPlayback.slide(story(4), now).ready)
        assertEquals(StoryStyle.decode(spec)?.font, StoryFont.Serif.key)
    }

    @Test
    fun viewersAreNamedByDisplayNameThenUsername() {
        val view = StoryViewEntity(Ulid.parse(StorySamples.storyId(0)), StorySamples.userId(1), now.minusSeconds(600), "🔥")
        val named = UserEntity(id = StorySamples.userId(1), displayName = "Björn", username = "bjorn", createdAt = now, updatedAt = now)
        assertEquals("Björn", StoryPlayback.viewer(view, named, now).name)
        assertEquals("@bjorn", StoryPlayback.viewer(view, named.copy(displayName = " "), now).name)
        assertEquals("?", StoryPlayback.viewer(view, null, now).name)
        assertEquals(10L, StoryPlayback.viewer(view, null, now).minutesAgo)
        assertEquals("🔥", StoryPlayback.viewer(view, null, now).reaction)
    }

    @Test
    fun `muted authors are skipped when continuing to the next author`() {
        assertEquals(listOf("a", "c"), StoryPlayback.authorOrder(listOf("a", "b", "c"), setOf("b"), "a"))
        assertEquals(listOf("a", "b"), StoryPlayback.authorOrder(listOf("a", "b"), setOf("b"), "b"))
    }
}
