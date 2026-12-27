package org.koitharu.kotatsu.core.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Releases up to 3.0.109 used database versions 28..33 for their own changes, while later releases use 28..30 for
 * different ones. The version number does not tell which tables exist, so this checks the actual schema.
 * The unused `read_chapters` and `extension_repos` tables are left in place on purpose, to not lose user data.
 */
class MigrationTo34(startVersion: Int) : Migration(startVersion, 34) {

	override fun migrate(db: SupportSQLiteDatabase) {
		// Missing in the old releases. All of these are "IF NOT EXISTS"
		Migration27To28().migrate(db)
		Migration28To29().migrate(db)
		Migration29To30().migrate(db)
		// Room rejects unknown columns, and DROP COLUMN requires SQLite 3.35, so the tables are recreated
		if (db.hasAnyColumn("history", "max_percent")) {
			db.recreateTable(
				"history",
				"manga_id INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
					"chapter_id INTEGER NOT NULL, page INTEGER NOT NULL, scroll REAL NOT NULL, " +
					"percent REAL NOT NULL, deleted_at INTEGER NOT NULL, chapters INTEGER NOT NULL",
				"manga_id, created_at, updated_at, chapter_id, page, scroll, percent, deleted_at, chapters",
			)
		}
		if (db.hasAnyColumn("preferences", "cf_sharpening", "cf_denoising")) {
			db.recreateTable(
				"preferences",
				"manga_id INTEGER NOT NULL, mode INTEGER NOT NULL, cf_brightness REAL NOT NULL, " +
					"cf_contrast REAL NOT NULL, cf_invert INTEGER NOT NULL, cf_grayscale INTEGER NOT NULL, " +
					"cf_book INTEGER NOT NULL, title_override TEXT, cover_override TEXT, content_rating_override TEXT",
				"manga_id, mode, cf_brightness, cf_contrast, cf_invert, cf_grayscale, cf_book, " +
					"title_override, cover_override, content_rating_override",
			)
		}
	}

	private fun SupportSQLiteDatabase.hasAnyColumn(table: String, vararg columns: String): Boolean =
		query("PRAGMA table_info(`$table`)").use { cursor ->
			val nameIndex = cursor.getColumnIndexOrThrow("name")
			var found = false
			while (!found && cursor.moveToNext()) {
				found = cursor.getString(nameIndex) in columns
			}
			found
		}

	/** The new table is the one renamed, so that foreign keys pointing at [table] (stats to history) stay valid */
	private fun SupportSQLiteDatabase.recreateTable(table: String, definition: String, columns: String) {
		execSQL(
			"CREATE TABLE `${table}_tmp` ($definition, PRIMARY KEY(manga_id), FOREIGN KEY(manga_id) " +
				"REFERENCES manga(manga_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
		)
		execSQL("INSERT INTO `${table}_tmp` ($columns) SELECT $columns FROM `$table`")
		execSQL("DROP TABLE `$table`")
		execSQL("ALTER TABLE `${table}_tmp` RENAME TO `$table`")
	}
}
