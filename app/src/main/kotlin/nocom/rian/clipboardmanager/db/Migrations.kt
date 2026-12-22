package nocom.rian.clipboardmanager.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_3_4 = object : Migration(3, 4) {

    override fun migrate(db: SupportSQLiteDatabase) {

        db.execSQL("""
            ALTER TABLE clipboardmanager
            ADD COLUMN window_label TEXT
        """.trimIndent())
    
        db.execSQL("""
            ALTER TABLE clipboardmanager
            ADD COLUMN activity_name TEXT
        """.trimIndent())
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE clipboardmanager ADD COLUMN previous_app_name TEXT")
        db.execSQL("ALTER TABLE clipboardmanager ADD COLUMN previous_package_name TEXT")
        db.execSQL("ALTER TABLE clipboardmanager ADD COLUMN previous_window_label TEXT")
        db.execSQL("ALTER TABLE clipboardmanager ADD COLUMN previous_activity_name TEXT")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // 1. Secondary indexes matching @Entity(indices = [...]) on ClipboardItem
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_clips_pinned_timestamp` ON `clipboardmanager` (`is_pinned`, `timestamp`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_clips_timestamp` ON `clipboardmanager` (`timestamp`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_clips_favorite` ON `clipboardmanager` (`is_favorite`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_clips_sensitive` ON `clipboardmanager` (`is_sensitive`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_clips_mime_type` ON `clipboardmanager` (`mime_type`)")

        // 2. External-content FTS4 table matching Room's @Fts4(contentEntity = ClipboardItem::class)
        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS `clipboardmanager_fts`
            USING FTS4(
                `clip` TEXT,
                `label` TEXT,
                `appName` TEXT,
                `packageName` TEXT,
                `window_label` TEXT,
                `activity_name` TEXT,
                `previous_app_name` TEXT,
                `previous_package_name` TEXT,
                `previous_window_label` TEXT,
                `previous_activity_name` TEXT,
                tokenize=unicode61,
                content=`clipboardmanager`
            )
            """.trimIndent()
        )

        // 3. Content sync triggers (matching Room's generated triggers)
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_clipboardmanager_fts_BEFORE_UPDATE
            BEFORE UPDATE ON `clipboardmanager`
            BEGIN
                DELETE FROM `clipboardmanager_fts` WHERE `docid`=OLD.`rowid`;
            END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_clipboardmanager_fts_BEFORE_DELETE
            BEFORE DELETE ON `clipboardmanager`
            BEGIN
                DELETE FROM `clipboardmanager_fts` WHERE `docid`=OLD.`rowid`;
            END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_clipboardmanager_fts_AFTER_UPDATE
            AFTER UPDATE ON `clipboardmanager`
            BEGIN
                INSERT INTO `clipboardmanager_fts`(
                    `docid`, `clip`, `label`, `appName`, `packageName`,
                    `window_label`, `activity_name`,
                    `previous_app_name`, `previous_package_name`,
                    `previous_window_label`, `previous_activity_name`
                ) VALUES (
                    NEW.`rowid`, NEW.`clip`, NEW.`label`, NEW.`appName`, NEW.`packageName`,
                    NEW.`window_label`, NEW.`activity_name`,
                    NEW.`previous_app_name`, NEW.`previous_package_name`,
                    NEW.`previous_window_label`, NEW.`previous_activity_name`
                );
            END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_clipboardmanager_fts_AFTER_INSERT
            AFTER INSERT ON `clipboardmanager`
            BEGIN
                INSERT INTO `clipboardmanager_fts`(
                    `docid`, `clip`, `label`, `appName`, `packageName`,
                    `window_label`, `activity_name`,
                    `previous_app_name`, `previous_package_name`,
                    `previous_window_label`, `previous_activity_name`
                ) VALUES (
                    NEW.`rowid`, NEW.`clip`, NEW.`label`, NEW.`appName`, NEW.`packageName`,
                    NEW.`window_label`, NEW.`activity_name`,
                    NEW.`previous_app_name`, NEW.`previous_package_name`,
                    NEW.`previous_window_label`, NEW.`previous_activity_name`
                );
            END
            """.trimIndent()
        )

        // 4. Populate FTS4 index for all existing clips
        db.execSQL("INSERT INTO `clipboardmanager_fts`(`clipboardmanager_fts`) VALUES('rebuild')")
    }
}