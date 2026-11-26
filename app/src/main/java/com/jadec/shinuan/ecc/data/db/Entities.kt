package com.jadec.shinuan.ecc.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "apk_projects")
data class ApkProjectEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val minSdk: Int,
    val targetSdk: Int,
    val apkPath: String,
    val isInstalledSource: Boolean,
    val apkSizeBytes: Long,
    val dexCount: Int,
    val totalClasses: Int,
    val isFlutterApp: Boolean = false,
    val flutterMode: String = "",
    val flutterAbi: String = "",
    val flutterDartLibsCount: Int = 0,
    val permissionsJson: String,
    val indexingComplete: Boolean,
    val lastOpenedAt: Long,
    val exportedZipName: String = "",
    val exportedZipLocation: String = "",
    val exportedZipUri: String = "",
    val exportedZipSizeBytes: Long = 0L
)

@Entity(
    tableName = "dex_classes",
    indices = [
        Index(value = ["projectId", "packagePath"]),
        Index(value = ["projectId", "className"])
    ]
)
data class DexClassEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: String,
    val descriptor: String,
    val className: String,
    val packagePath: String,
    val dexEntryName: String,
    val accessFlags: Int,
    val methodCount: Int,
    val fieldCount: Int
)

@Entity(
    tableName = "flutter_libraries",
    indices = [
        Index(value = ["projectId", "packageName"]),
        Index(value = ["projectId", "libraryUri"])
    ]
)
data class FlutterLibraryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: String,
    val libraryUri: String,
    val packageName: String,
    val fileName: String,
    val sourceEntryPath: String,
    val symbolsJson: String,
    val stringsJson: String,
    val symbolCount: Int
)

@Entity(
    tableName = "apk_resources",
    indices = [Index(value = ["projectId", "category"])]
)
data class ApkResourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val projectId: String,
    val entryPath: String,
    val category: String,
    val uncompressedSize: Long
)

@Entity(
    tableName = "class_cache_entries",
    indices = [Index(value = ["projectId"]), Index(value = ["lastAccessedAt"])]
)
data class ClassCacheEntity(
    @PrimaryKey val cacheKey: String,
    val projectId: String,
    val descriptor: String,
    val format: String,
    val filePath: String,
    val compressedSizeBytes: Long,
    val lastAccessedAt: Long
)
