package com.aether.core.sync.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import com.aether.core.common.dispatchers.AetherDispatchers
import com.aether.core.common.log.SafeLogger
import com.aether.core.common.time.Clock
import com.aether.core.common.wipe
import com.aether.core.crypto.MalformedDataException
import com.aether.core.crypto.backup.BackupRestoreSink
import com.aether.core.crypto.backup.MediaManifestEntry
import com.aether.core.crypto.backup.RestoreInfo
import com.aether.core.database.AetherDatabase
import com.aether.core.database.DatabaseTransactionRunner
import com.aether.core.database.model.ChatType
import com.aether.core.database.model.MessageStatus
import com.aether.core.database.model.TransferState
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.withContext

/**
 * Brings the rows of a backup ([DatabaseSnapshotSource]) into the database of a phone that has just signed in.
 *
 * Streams arrive verified and are spooled, encrypted with a key that only lives in memory, until [commit] writes them
 * all in one transaction: a restore that fails half way leaves nothing behind. Rows this phone already has win, so
 * messages that arrived since signing in stay; a chat with the same person or purpose is recognised even though its id
 * differs. What belonged to the old phone is not taken over: its sessions and devices, mailbox position, pending sends
 * and file paths. Media is fetched again from the server on demand, with the keys in the restored rows.
 *
 * Columns this version does not know are skipped and columns the backup lacks take their defaults, so a backup made by
 * an older version of the app restores as well.
 */
class DatabaseRestoreSink(
    private val database: AetherDatabase,
    private val transaction: DatabaseTransactionRunner,
    private val spoolDir: File,
    private val clock: Clock,
    private val dispatchers: AetherDispatchers,
) : BackupRestoreSink {
    private val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
    private val spools = LinkedHashMap<String, Spool>()

    /** Messages this restore added. */
    var restoredMessages = 0
        private set

    private inner class Spool(val file: File) {
        // Not "iv": within Cipher.apply that is the cipher's own.
        private val startBlock = ByteArray(IV_BYTES).also(SecureRandom()::nextBytes)
        val out: OutputStream = BufferedOutputStream(CipherOutputStream(file.outputStream(), cipher(Cipher.ENCRYPT_MODE)))

        fun input(): InputStream = BufferedInputStream(CipherInputStream(file.inputStream(), cipher(Cipher.DECRYPT_MODE)))

        private fun cipher(mode: Int) =
            Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(startBlock)) }
    }

    override suspend fun begin(info: RestoreInfo) = withContext(dispatchers.io) {
        // Left behind when the process died during an earlier restore; unreadable without its key.
        spoolDir.deleteRecursively()
        spoolDir.mkdirs()
        Unit
    }

    override suspend fun writeChunk(stream: String, data: ByteArray) = withContext(dispatchers.io) {
        val table = stream.removePrefix(STREAM_PREFIX)
        if (table == stream || table !in RESTORED) return@withContext
        spools.getOrPut(table) { Spool(File.createTempFile("restore-", ".rows", spoolDir)) }.out.write(data)
    }

    override suspend fun endStream(stream: String, totalLength: Long) = withContext(dispatchers.io) {
        spools[stream.removePrefix(STREAM_PREFIX)]?.out?.close() ?: Unit
    }

    override suspend fun restoreMedia(entries: List<MediaManifestEntry>) = Unit

    override suspend fun commit() = withContext(dispatchers.io) {
        try {
            transaction {
                val db = database.openHelper.writableDatabase
                // Parents and children come table by table; every reference is checked when the transaction ends.
                db.execSQL("PRAGMA defer_foreign_keys = ON")
                val chats = HashMap<String, String>()
                val ownRows = db.query("SELECT COALESCE(MAX(local_id), 0) FROM messages").use {
                    if (it.moveToFirst()) it.getLong(0) else 0L
                }
                RESTORED.forEach { table -> spools[table]?.let { spool -> spool.input().use { insertAll(db, table, it, chats) } } }
                dropOrphans(db)
                adopt(db, ownRows)
            }
        } finally {
            discard()
        }
        SafeLogger.i(TAG) { "restored $restoredMessages message(s)" }
    }

    override suspend fun abort() = withContext(dispatchers.io) { discard() }

    private fun discard() {
        spools.values.forEach { runCatching { it.out.close() } }
        spools.clear()
        spoolDir.deleteRecursively()
        key.wipe()
    }

    /** [chats] maps the backup's chat ids to this phone's where both have the chat. */
    private fun insertAll(db: SupportSQLiteDatabase, table: String, input: InputStream, chats: MutableMap<String, String>) {
        val rows = DataInputStream(input)
        if (rows.readUTF() != DatabaseSnapshotSource.MAGIC || rows.readUTF() != table) throw MalformedDataException("not a dump of $table")
        val columnCount = rows.readInt()
        if (columnCount !in 1..MAX_COLUMNS) throw MalformedDataException("column count")
        val columns = List(columnCount) { rows.readUTF() }
        val known = insertable(db, table)
        val used = columns.indices.filter { columns[it] in known }
        if (used.isEmpty()) return
        val names = used.joinToString { "\"${columns[it]}\"" }
        val marks = used.joinToString { "?" }
        val chatColumns = used.filter { table != CHATS && columns[it] in CHAT_REFERENCES }.toSet()
        val dropped = DEVICE_BOUND[table].orEmpty()
        db.compileStatement("INSERT OR IGNORE INTO \"$table\" ($names) VALUES ($marks)").use { insert ->
            while (true) {
                val row = readRow(rows, columns.size) ?: break
                if (table == CHATS && matchesExisting(db, columns, row, chats)) continue
                insert.clearBindings()
                used.forEachIndexed { i, column ->
                    val value = when (column) {
                        in chatColumns -> chats[row[column]] ?: row[column]
                        else -> row[column].takeIf { columns[column] !in dropped }
                    }
                    when (value) {
                        null -> insert.bindNull(i + 1)
                        is Long -> insert.bindLong(i + 1, value)
                        is Double -> insert.bindDouble(i + 1, value)
                        is String -> insert.bindString(i + 1, value)
                        is ByteArray -> insert.bindBlob(i + 1, value)
                    }
                }
                when {
                    insert.executeInsert() == -1L -> if (table == USERS) keepProfile(db, columns, row)
                    table == MESSAGES -> restoredMessages++
                }
            }
        }
    }

    /**
     * Someone who wrote before the restore is known by a number only, and so are we right after signing in: what the
     * backup knows about them is kept. Keys and safety-number checks are this phone's own.
     */
    private fun keepProfile(db: SupportSQLiteDatabase, columns: List<String>, row: Array<Any?>) {
        val kept = columns.indices.filter { columns[it] in PROFILE }
        val id = row.getOrNull(columns.indexOf("id"))
        if (kept.isEmpty() || id == null) return
        db.execSQL(
            "UPDATE OR IGNORE users SET ${kept.joinToString { "\"${columns[it]}\" = ?" }} WHERE id = ?",
            (kept.map { row[it] } + id).toTypedArray(),
        )
    }

    /** The table's columns, without a row number that SQLite hands out itself. */
    private fun insertable(db: SupportSQLiteDatabase, table: String): Set<String> =
        db.query("PRAGMA table_info(\"$table\")").use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(c.getColumnIndexOrThrow("name"))) }
        } - ROW_NUMBERS

    /** Chat ids are chosen by each device: a 1:1 chat is the same when its peer is, and there is one note to self. */
    private fun matchesExisting(
        db: SupportSQLiteDatabase,
        columns: List<String>,
        row: Array<Any?>,
        chats: MutableMap<String, String>,
    ): Boolean {
        val id = row[columns.indexOf("id")] as? String ?: throw MalformedDataException("chat without an id")
        val peer = row.getOrNull(columns.indexOf("peer_user_id")) as? String
        val type = row.getOrNull(columns.indexOf("type")) as? Long
        val existing = when {
            peer != null -> db.query("SELECT id FROM chats WHERE peer_user_id = ?", arrayOf(peer))
            type == NOTE_TO_SELF -> db.query("SELECT id FROM chats WHERE type = ?", arrayOf(NOTE_TO_SELF))
            else -> return false
        }.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        if (existing == null || existing == id) return false
        chats[id] = existing
        return true
    }

    private fun readRow(rows: DataInputStream, columns: Int): Array<Any?>? {
        val tag = try {
            rows.readByte().toInt()
        } catch (e: EOFException) {
            throw MalformedDataException("truncated dump", e)
        }
        if (tag == DatabaseSnapshotSource.END) return null
        if (tag != DatabaseSnapshotSource.ROW) throw MalformedDataException("bad row")
        return Array(columns) {
            when (rows.readByte().toInt()) {
                DatabaseSnapshotSource.T_NULL -> null
                DatabaseSnapshotSource.T_INT -> rows.readLong()
                DatabaseSnapshotSource.T_REAL -> rows.readDouble()
                DatabaseSnapshotSource.T_TEXT -> String(readBytes(rows), Charsets.UTF_8)
                DatabaseSnapshotSource.T_BLOB -> readBytes(rows)
                else -> throw MalformedDataException("bad value")
            }
        }
    }

    private fun readBytes(rows: DataInputStream): ByteArray {
        val size = rows.readInt()
        if (size !in 0..MAX_VALUE_BYTES) throw MalformedDataException("value size")
        return ByteArray(size).also(rows::readFully)
    }

    /**
     * The old phone dumped its tables one after another while it was in use, so a row may refer to one that was
     * written later, or belong to a row that lost against this phone's own.
     */
    private fun dropOrphans(db: SupportSQLiteDatabase) {
        while (true) {
            val orphans = db.query("PRAGMA foreign_key_check").use { c ->
                buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
            }
            if (orphans.isEmpty()) return
            orphans.forEach { (table, row) -> db.execSQL("DELETE FROM \"$table\" WHERE rowid = ?", arrayOf<Any>(row)) }
        }
    }

    /** Settles what the old phone had not finished. */
    private fun adopt(db: SupportSQLiteDatabase, ownRows: Long) {
        val now = clock.nowMillis()
        // Without its outbox row nothing would ever send it; the user can retry. What is scheduled for later still goes.
        db.execSQL(
            "UPDATE messages SET status = ?, scheduled_at = NULL WHERE local_id > ? AND is_outgoing = 1 " +
                "AND (status IN (?, ?) OR (status = ? AND scheduled_at <= ?))",
            arrayOf<Any>(
                MessageStatus.FAILED.code,
                ownRows,
                MessageStatus.QUEUED.code,
                MessageStatus.SENDING.code,
                MessageStatus.SCHEDULED.code,
                now,
            ),
        )
        db.execSQL(
            "UPDATE attachments SET transfer_state = ?, transferred_bytes = 0 WHERE local_path IS NULL AND remote_id IS NOT NULL",
            arrayOf<Any>(TransferState.REMOTE.code),
        )
        db.execSQL(
            "UPDATE stories SET transfer_state = ? WHERE local_path IS NULL AND remote_id IS NOT NULL",
            arrayOf<Any>(TransferState.REMOTE.code),
        )
        // Summaries of chats both phones had; the others came with theirs.
        db.execSQL(
            "UPDATE chats SET last_message_id = " +
                "(SELECT id FROM messages WHERE chat_id = chats.id AND $IN_TIMELINE ORDER BY timestamp DESC, id DESC LIMIT 1), " +
                "last_message_at = (SELECT MAX(timestamp) FROM messages WHERE chat_id = chats.id AND $IN_TIMELINE) " +
                "WHERE EXISTS (SELECT 1 FROM messages WHERE chat_id = chats.id AND $IN_TIMELINE)",
        )
    }

    private companion object {
        const val TAG = "Restore"

        /** Thread replies and messages still waiting to be sent never stand for a chat in the list. */
        const val IN_TIMELINE = "thread_root_id IS NULL AND scheduled_at IS NULL"
        const val STREAM_PREFIX = "table/"
        const val CHATS = "chats"
        const val USERS = "users"
        const val MESSAGES = "messages"
        const val KEY_BYTES = 32
        const val IV_BYTES = 16
        const val MAX_COLUMNS = 512
        const val MAX_VALUE_BYTES = 16 * 1024 * 1024
        val NOTE_TO_SELF = ChatType.NOTE_TO_SELF.code.toLong()

        /** Parents first. Tables missing here belong to the device: devices, outbox, sync_state, db_meta, metering. */
        val RESTORED = listOf(
            USERS, CHATS, "communities", "groups", "group_members", "channels", "broadcast_members", MESSAGES, "reactions",
            "attachments", "read_receipts", "polls", "poll_options", "poll_votes", "checklist_items", "message_edits",
            "pinned_messages", "starred_messages", "mentions", "link_previews", "message_locations", "contact_cards",
            "drafts", "chat_folders", "chat_folder_members", "reaction_tombstones", "pin_tombstones", "call_logs", "stories",
            "story_views", "story_audience_members",
        )

        /** Columns holding a chat id (a group's own id equals its chat's, but is the same on every device). */
        val CHAT_REFERENCES = setOf("chat_id", "announcement_chat_id")

        val PROFILE = setOf(
            "username", "display_name", "phone_e164", "about", "avatar_remote_id", "avatar_thumb_hash", "is_contact", "is_blocked",
            "is_close_friend", "profile_name", "profile_version",
        )

        val ROW_NUMBERS = setOf("local_id")

        /** Files that are on the old phone only. */
        val DEVICE_BOUND = mapOf(
            USERS to setOf("avatar_local_path"),
            "attachments" to setOf("local_path", "micro_preview_path"),
            "stories" to setOf("local_path", "preview_local_path"),
            "message_locations" to setOf("map_thumbnail_path"),
        )
    }
}
