package com.jadec.shinuan.ecc.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        ApkProjectEntity::class,
        DexClassEntity::class,
        FlutterLibraryEntity::class,
        ApkResourceEntity::class,
        ClassCacheEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class JaDecDatabase : RoomDatabase() {
    abstract fun apkProjectDao(): ApkProjectDao
    abstract fun dexClassDao(): DexClassDao
    abstract fun flutterLibraryDao(): FlutterLibraryDao
    abstract fun apkResourceDao(): ApkResourceDao
    abstract fun classCacheDao(): ClassCacheDao

    companion object {
        @Volatile
        private var INSTANCE: JaDecDatabase? = null

        fun getInstance(context: Context): JaDecDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    JaDecDatabase::class.java,
                    "jadec_workspace.db"
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
