package io.github.caqingtgas.shioribox.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [GameEntryEntity::class],
    version = 1,
    exportSchema = false,
)
abstract class ShioriDatabase : RoomDatabase() {
    abstract fun gameDao(): GameEntryDao

    companion object {
        @Volatile
        private var instance: ShioriDatabase? = null

        fun getInstance(context: Context): ShioriDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    ShioriDatabase::class.java,
                    "shioribox.db",
                ).build().also { instance = it }
            }
    }
}
