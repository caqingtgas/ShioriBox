package io.github.caqingtgas.shioribox.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [GameEntryEntity::class],
    version = 5,
    exportSchema = false,
)
abstract class ShioriDatabase : RoomDatabase() {
    abstract fun gameDao(): GameEntryDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE games ADD COLUMN autoFitWindow INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE games ADD COLUMN extractedIconPath TEXT")
                db.execSQL("ALTER TABLE games ADD COLUMN variantLabel TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE games ADD COLUMN isPrimaryLaunch INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE games ADD COLUMN mountVirtualCdRom INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE games ADD COLUMN rendererSource TEXT")
                db.execSQL("ALTER TABLE games ADD COLUMN wineRuntimeSource TEXT")
                db.execSQL("ALTER TABLE games ADD COLUMN virtualDesktopSource TEXT")
                db.execSQL("ALTER TABLE games ADD COLUMN launchTrack TEXT NOT NULL DEFAULT 'AUTO'")
                db.execSQL("ALTER TABLE games ADD COLUMN launchTrackSource TEXT NOT NULL DEFAULT 'AUTO'")
                db.execSQL("ALTER TABLE games ADD COLUMN customCoverPath TEXT")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE games ADD COLUMN fastForwardMode TEXT NOT NULL DEFAULT 'CTRL'")
            }
        }

        @Volatile
        private var instance: ShioriDatabase? = null

        fun getInstance(context: Context): ShioriDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ShioriDatabase::class.java,
                    "shioribox.db",
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                    .also { instance = it }
            }
    }
}
