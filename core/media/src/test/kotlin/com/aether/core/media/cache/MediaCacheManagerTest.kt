package com.aether.core.media.cache

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.aether.core.common.id.UlidGenerator
import com.aether.core.common.time.FakeClock
import com.aether.core.database.model.TransferState
import com.aether.core.media.autodownload.AutoDownloadCategory
import com.aether.core.media.autodownload.AutoDownloadNetwork
import com.aether.core.media.autodownload.MediaSettingsRepository
import com.aether.core.media.storage.MediaWorkspace
import com.aether.core.media.testing.MediaDbFixture
import com.aether.core.media.testing.TestDispatchers
import java.io.File
import java.time.Instant
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaCacheManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private val clock = FakeClock()
    private val fixture = MediaDbFixture(clock)

    @After
    fun tearDown() = fixture.close()

    @Test
    fun trimsLeastRecentlyUsedAndForgetsDownloadedFiles() = runTest {
        val ws = MediaWorkspace(tmp.newFolder("files"), tmp.newFolder("cache"))
        val prefsFile = File(tmp.root, "s.preferences_pb")
        val settings = MediaSettingsRepository(PreferenceDataStoreFactory.create(scope = TestScope(testScheduler)) { prefsFile })
        val manager = MediaCacheManager(ws, settings, fixture.db.attachmentDao(), clock, TestDispatchers())
        val id = fixture.newOutgoingAttachment(tmp.newFile().apply { writeBytes(ByteArray(10)) })
        val dao = fixture.db.attachmentDao()
        val old = File(ws.downloadsDir, "$id.webp").apply { writeBytes(ByteArray(600)); setLastModified(1_000) }
        dao.setLocalPath(id, old.absolutePath, Instant.EPOCH)
        val chunkDir = File(ws.chunkCacheDir, "01HZZZZZZZZZZZZZZZZZZZZZZZ").apply { mkdirs() }
        val fresh = File(chunkDir, "0").apply { writeBytes(ByteArray(600)); setLastModified(9_000) }
        // Without a server copy the download is the only one, so an automatic trim takes the chunk and keeps it.
        assertEquals(600L, manager.trimTo(700))
        assertTrue(old.exists())
        fresh.parentFile!!.mkdirs()
        fresh.writeBytes(ByteArray(600))
        fresh.setLastModified(9_000)
        dao.setRemote(id, UlidGenerator(clock).next().toString(), TransferState.DOWNLOADED, Instant.EPOCH)
        val outgoing = ws.newOutgoingFile("mp4").apply { writeBytes(ByteArray(5_000)) }

        assertEquals(1200L, manager.usage().totalBytes)
        assertEquals(600L, manager.trimTo(700))
        assertFalse(old.exists())
        assertTrue(fresh.exists())
        assertTrue(outgoing.exists())
        val row = dao.get(id)!!
        assertNull(row.localPath)
        assertEquals(TransferState.REMOTE, row.transferState)

        settings.setAutoDownload(AutoDownloadNetwork.WIFI, AutoDownloadCategory.VIDEOS, false)
        settings.setCacheCap(CacheCap.MB_500)
        val current = settings.current()
        assertFalse(current.matrix.isEnabled(AutoDownloadNetwork.WIFI, AutoDownloadCategory.VIDEOS))
        assertEquals(CacheCap.MB_500, current.cacheCap)
        assertEquals(600L, manager.clearAll())
    }
}
