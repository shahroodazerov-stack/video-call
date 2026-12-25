package com.aether.core.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Registry of hand-written schema migrations. Version 1 is the baseline schema; every entry is exercised by
 * `AetherMigrationTest` against the exported schema JSON of its end version.
 */
object AetherMigrations {
    /**
     * 1 → 2: LWW tombstones for reactions (Phase 094, gap G6) and pins (Phase 109, gap G5), so removals synced over
     * the wire win over older adds that arrive late.
     */
    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `reaction_tombstones` (`message_id` TEXT NOT NULL, `reactor_user_id` TEXT NOT NULL, " +
                    "`hlc` INTEGER NOT NULL, PRIMARY KEY(`message_id`, `reactor_user_id`), " +
                    "FOREIGN KEY(`message_id`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `pin_tombstones` (`chat_id` TEXT NOT NULL, `message_id` TEXT NOT NULL, " +
                    "`hlc` INTEGER NOT NULL, PRIMARY KEY(`chat_id`, `message_id`), " +
                    "FOREIGN KEY(`chat_id`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                    "FOREIGN KEY(`message_id`) REFERENCES `messages`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_pin_tombstones_message_id` ON `pin_tombstones` (`message_id`)")
        }
    }

    /**
     * 2 → 3: story media pointers (Phases 161–162). Received stories keep the plaintext size and digest needed to
     * decrypt and verify their media, plus the micro-preview object fetched first on 2G/3G.
     */
    val MIGRATION_2_3: Migration = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `stories` ADD COLUMN `size_bytes` INTEGER")
            db.execSQL("ALTER TABLE `stories` ADD COLUMN `sha256` BLOB")
            db.execSQL("ALTER TABLE `stories` ADD COLUMN `preview_remote_id` TEXT")
            db.execSQL("ALTER TABLE `stories` ADD COLUMN `preview_media_key` BLOB")
            db.execSQL("ALTER TABLE `stories` ADD COLUMN `preview_size_bytes` INTEGER")
            db.execSQL("ALTER TABLE `stories` ADD COLUMN `preview_local_path` TEXT")
        }
    }

    /**
     * 3 → 4: the disappearing-message timer becomes a chat-wide setting synced between participants; its HLC lets
     * concurrent changes converge last-writer-wins. Timers already set keep stamp 0, so any synced change wins.
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `chats` ADD COLUMN `disappearing_timer_hlc` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** 4 → 5: `SYSTEM` rows record a structured event (a timer change), rendered as a localised timeline notice. */
    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `system_event` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `system_value` INTEGER")
        }
    }

    /** 5 → 6: group notices (members added or removed, renames, roles) carry a text argument. */
    val MIGRATION_5_6: Migration = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `system_args` TEXT")
        }
    }

    /** 6 → 7: message requests — 1:1 chats started by non-contacts stay out of the inbox until accepted. */
    val MIGRATION_6_7: Migration = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `chats` ADD COLUMN `is_request` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** 7 → 8: end-to-end encrypted profile sharing — each user's own chosen name and profile versions. */
    val MIGRATION_7_8: Migration = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `users` ADD COLUMN `profile_name` TEXT")
            db.execSQL("ALTER TABLE `users` ADD COLUMN `profile_version` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `users` ADD COLUMN `profile_shared_version` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** 8 → 9: envelopes already dealt with, so a redelivered one is not mistaken for an unreadable one. */
    val MIGRATION_8_9: Migration = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `handled_envelopes` (`id` TEXT NOT NULL, `handled_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_handled_envelopes_handled_at` ON `handled_envelopes` (`handled_at`)")
        }
    }

    /** 9 → 10: broadcast lists, and messages deleted by a group admin. */
    val MIGRATION_9_10: Migration = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `revoked_by_admin` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `messages` ADD COLUMN `broadcast_id` TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_broadcast_id` ON `messages` (`broadcast_id`)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `broadcast_members` (`chat_id` TEXT NOT NULL, `user_id` TEXT NOT NULL, " +
                    "PRIMARY KEY(`chat_id`, `user_id`), " +
                    "FOREIGN KEY(`chat_id`) REFERENCES `chats`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
                    "FOREIGN KEY(`user_id`) REFERENCES `users`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_broadcast_members_user_id` ON `broadcast_members` (`user_id`)")
        }
    }

    val ALL: List<Migration> = listOf(
        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
        MIGRATION_9_10,
    )
}
