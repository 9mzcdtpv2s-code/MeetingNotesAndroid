package com.dsh.meetingnotes.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [SessionEntity::class, SegmentEntity::class],
    version = 1,
    exportSchema = true
)
abstract class MeetingDatabase : RoomDatabase() {

    abstract fun meetingDao(): MeetingDao

    companion object {
        private const val DB_NAME = "meeting_notes.db"

        @Volatile
        private var instance: MeetingDatabase? = null

        fun get(context: Context): MeetingDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    MeetingDatabase::class.java,
                    DB_NAME
                )
                    // 原型阶段：结构变了就重建。正式上线前要换成 addMigrations()
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { instance = it }
            }
    }
}
