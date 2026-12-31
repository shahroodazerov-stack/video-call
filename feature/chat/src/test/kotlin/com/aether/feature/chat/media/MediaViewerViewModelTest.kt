package com.aether.feature.chat.media

import androidx.lifecycle.SavedStateHandle
import com.aether.core.common.dispatchers.SingleAetherDispatchers
import com.aether.core.common.id.Ulid
import com.aether.core.database.dao.AttachmentDao
import com.aether.core.database.entity.AttachmentEntity
import com.aether.core.database.model.AttachmentKind
import com.aether.core.database.model.TransferState
import com.aether.core.media.document.DocumentPreparer
import com.aether.core.media.pip.FloatingPlayerController
import com.aether.core.media.thumbnail.ThumbnailLoader
import com.aether.core.media.transfer.download.EncryptedMediaUris
import com.aether.core.media.transfer.download.MediaDownloadScheduler
import com.aether.feature.chat.media.viewer.ExportRequest
import com.aether.feature.chat.media.viewer.MediaExporter
import com.aether.feature.chat.media.viewer.MediaViewerState
import com.aether.feature.chat.media.viewer.MediaViewerViewModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The media viewer follows the message's attachments, downloads what is missing and hands videos to the floating player. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class MediaViewerViewModelTest {
    private val chatId = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZ0")
    private val messageId = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZZ1")
    private val rows = MutableStateFlow<List<AttachmentEntity>>(emptyList())
    private val dao = mockk<AttachmentDao> { every { observeForMessage(messageId) } returns rows }
    private val downloads = mockk<MediaDownloadScheduler>(relaxed = true)
    private val floating = mockk<FloatingPlayerController>(relaxed = true)

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun entity(n: Int, kind: AttachmentKind, mime: String, remote: Boolean = true) = AttachmentEntity(
        id = Ulid.parse("01HZZZZZZZZZZZZZZZZZZZZZA$n"),
        messageId = messageId,
        position = n,
        kind = kind,
        mimeType = mime,
        sizeBytes = 1_000,
        width = 1600,
        height = 900,
        remoteId = if (remote) "r$n" else null,
        transferState = TransferState.REMOTE,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
    )

    private fun viewModel(index: Int = 0) = MediaViewerViewModel(
        SavedStateHandle(mapOf("chatId" to chatId.toString(), "messageId" to messageId.toString(), "index" to index)),
        dao,
        mockk<DocumentPreparer>(relaxed = true),
        downloads,
        floating,
        mockk<ThumbnailLoader>(relaxed = true),
        SingleAetherDispatchers(UnconfinedTestDispatcher()),
        mockk<MediaExporter>(relaxed = true),
    )

    @Test
    fun photosAndVideosPageTogetherAndMissingFilesDownload() = runTest {
        val photo = entity(1, AttachmentKind.IMAGE, "image/jpeg")
        val video = entity(2, AttachmentKind.VIDEO, "video/mp4")
        rows.value = listOf(video, photo)
        val vm = viewModel()
        val state = vm.state.first { it is MediaViewerState.Visual } as MediaViewerState.Visual
        assertEquals(listOf(photo.id.toString(), video.id.toString()), state.items.map { it.key })
        assertTrue(state.items[1].isVideo)
        assertEquals(16f / 9f, state.items[0].aspectRatio, 0.001f)
        verify { downloads.enqueue(photo.id) }
        verify { downloads.enqueue(video.id) }

        vm.playVideo(1)
        verify { floating.popOut(EncryptedMediaUris.forAttachment(video.id), "$chatId/$messageId", any(), 16f / 9f) }
    }

    @Test
    fun theViewerOpensOnTheTappedAlbumItem() = runTest {
        assertEquals(2, viewModel(index = 2).initialIndex)
    }

    @Test
    fun onlyFilesOnDiskCanBeSaved() = runTest {
        rows.value = listOf(entity(1, AttachmentKind.DOCUMENT, "application/pdf").copy(fileName = "a.pdf"))
        val vm = viewModel()
        assertNull(vm.exportRequest(0))
        rows.value = rows.value.map { it.copy(localPath = "/tmp/a.pdf") }
        assertEquals(ExportRequest("a.pdf", "application/pdf"), vm.exportRequest(0))
    }

    @Test
    fun aDocumentWaitsForItsDownloadAndAnEmptyMessageIsMissing() = runTest {
        rows.value = listOf(entity(3, AttachmentKind.DOCUMENT, "application/pdf").copy(fileName = "report.pdf"))
        val vm = viewModel()
        val doc = vm.state.first { it is MediaViewerState.Document } as MediaViewerState.Document
        assertEquals("report.pdf", doc.name)
        assertEquals(null, doc.file)

        rows.value = emptyList()
        assertEquals(MediaViewerState.Missing, vm.state.first { it == MediaViewerState.Missing })
    }
}
