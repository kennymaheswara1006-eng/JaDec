package com.jadec.shinuan.ecc.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ApkProjectDao {
    @Query("SELECT * FROM apk_projects ORDER BY lastOpenedAt DESC")
    fun observeAllProjects(): Flow<List<ApkProjectEntity>>

    @Query("SELECT * FROM apk_projects WHERE id = :projectId LIMIT 1")
    suspend fun getProjectById(projectId: String): ApkProjectEntity?

    @Query("SELECT * FROM apk_projects WHERE id = :projectId LIMIT 1")
    fun observeProjectById(projectId: String): Flow<ApkProjectEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProject(project: ApkProjectEntity)

    @Query("UPDATE apk_projects SET lastOpenedAt = :timestamp WHERE id = :projectId")
    suspend fun touchProject(projectId: String, timestamp: Long)

    @Query("DELETE FROM apk_projects WHERE id = :projectId")
    suspend fun deleteProjectById(projectId: String)

    @Query(
        """
        UPDATE apk_projects
        SET exportedZipName = :zipName,
            exportedZipLocation = :zipLocation,
            exportedZipUri = :zipUri,
            exportedZipSizeBytes = :zipSizeBytes
        WHERE id = :projectId
        """
    )
    suspend fun updateExportedZip(
        projectId: String,
        zipName: String,
        zipLocation: String,
        zipUri: String,
        zipSizeBytes: Long
    )
}

data class PackageSummaryTuple(
    val packagePath: String,
    val classCount: Int
)

@Dao
interface DexClassDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertClasses(classes: List<DexClassEntity>)

    @Query("DELETE FROM dex_classes WHERE projectId = :projectId")
    suspend fun deleteByProject(projectId: String)

    @Query(
        """
        SELECT packagePath, COUNT(*) AS classCount
        FROM dex_classes
        WHERE projectId = :projectId
          AND (:query = '' OR packagePath LIKE '%' || :query || '%' OR className LIKE '%' || :query || '%')
        GROUP BY packagePath
        ORDER BY packagePath ASC
        LIMIT 400
        """
    )
    fun observePackageSummaries(projectId: String, query: String): Flow<List<PackageSummaryTuple>>

    @Query(
        """
        SELECT * FROM dex_classes
        WHERE projectId = :projectId
          AND (:packageFilter = '' OR packagePath = :packageFilter)
          AND (:query = '' OR className LIKE '%' || :query || '%' OR packagePath LIKE '%' || :query || '%')
        ORDER BY packagePath ASC, className ASC
        LIMIT :limit
        """
    )
    fun observeClassesFiltered(
        projectId: String,
        packageFilter: String,
        query: String,
        limit: Int = 350
    ): Flow<List<DexClassEntity>>

    @Query("SELECT * FROM dex_classes WHERE projectId = :projectId AND descriptor = :descriptor LIMIT 1")
    suspend fun findClass(projectId: String, descriptor: String): DexClassEntity?

    @Query("SELECT COUNT(*) FROM dex_classes WHERE projectId = :projectId")
    suspend fun countClasses(projectId: String): Int

    @Query("SELECT * FROM dex_classes WHERE projectId = :projectId AND packagePath = :packagePath ORDER BY className ASC LIMIT 60")
    suspend fun getClassesInPackage(projectId: String, packagePath: String): List<DexClassEntity>
}

@Dao
interface FlutterLibraryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLibraries(libraries: List<FlutterLibraryEntity>)

    @Query("DELETE FROM flutter_libraries WHERE projectId = :projectId")
    suspend fun deleteByProject(projectId: String)

    @Query(
        """
        SELECT packageName AS packagePath, COUNT(*) AS classCount
        FROM flutter_libraries
        WHERE projectId = :projectId
          AND (:query = '' OR packageName LIKE '%' || :query || '%' OR libraryUri LIKE '%' || :query || '%' OR symbolsJson LIKE '%' || :query || '%')
        GROUP BY packageName
        ORDER BY CASE WHEN packageName LIKE 'dart:%' THEN 1 ELSE 0 END, packageName ASC
        LIMIT 300
        """
    )
    fun observeFlutterPackages(projectId: String, query: String): Flow<List<PackageSummaryTuple>>

    @Query(
        """
        SELECT * FROM flutter_libraries
        WHERE projectId = :projectId
          AND (:packageFilter = '' OR packageName = :packageFilter)
          AND (:query = '' OR libraryUri LIKE '%' || :query || '%' OR fileName LIKE '%' || :query || '%' OR symbolsJson LIKE '%' || :query || '%')
        ORDER BY CASE WHEN packageName LIKE 'dart:%' THEN 1 ELSE 0 END, libraryUri ASC
        LIMIT 350
        """
    )
    fun observeFlutterLibraries(
        projectId: String,
        packageFilter: String,
        query: String
    ): Flow<List<FlutterLibraryEntity>>

    @Query("SELECT * FROM flutter_libraries WHERE projectId = :projectId AND libraryUri = :libraryUri LIMIT 1")
    suspend fun findLibrary(projectId: String, libraryUri: String): FlutterLibraryEntity?

    @Query("SELECT * FROM flutter_libraries WHERE projectId = :projectId ORDER BY libraryUri ASC")
    suspend fun getAllLibraries(projectId: String): List<FlutterLibraryEntity>
}

@Dao
interface ApkResourceDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertResources(resources: List<ApkResourceEntity>)

    @Query("DELETE FROM apk_resources WHERE projectId = :projectId")
    suspend fun deleteByProject(projectId: String)

    @Query(
        """
        SELECT * FROM apk_resources
        WHERE projectId = :projectId
          AND (:categoryFilter = 'ALL' OR category = :categoryFilter)
          AND (:query = '' OR entryPath LIKE '%' || :query || '%')
        ORDER BY CASE WHEN entryPath = 'AndroidManifest.xml' THEN 0 ELSE 1 END, entryPath ASC
        LIMIT 400
        """
    )
    fun observeResources(
        projectId: String,
        categoryFilter: String,
        query: String
    ): Flow<List<ApkResourceEntity>>

    @Query("SELECT * FROM apk_resources WHERE projectId = :projectId ORDER BY entryPath ASC")
    suspend fun getAllResources(projectId: String): List<ApkResourceEntity>
}

@Dao
interface ClassCacheDao {
    @Query("SELECT * FROM class_cache_entries WHERE cacheKey = :cacheKey LIMIT 1")
    suspend fun getEntry(cacheKey: String): ClassCacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntry(entry: ClassCacheEntity)

    @Query("UPDATE class_cache_entries SET lastAccessedAt = :timestamp WHERE cacheKey = :cacheKey")
    suspend fun touchEntry(cacheKey: String, timestamp: Long)

    @Query("SELECT COALESCE(SUM(compressedSizeBytes), 0) FROM class_cache_entries")
    fun observeTotalCacheBytes(): Flow<Long>

    @Query("SELECT COALESCE(SUM(compressedSizeBytes), 0) FROM class_cache_entries")
    suspend fun getTotalCacheBytes(): Long

    @Query("SELECT COUNT(*) FROM class_cache_entries")
    fun observeCachedCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM class_cache_entries WHERE projectId = :projectId")
    fun observeProjectCachedCount(projectId: String): Flow<Int>

    @Query("SELECT * FROM class_cache_entries ORDER BY lastAccessedAt ASC LIMIT :limit")
    suspend fun getOldestEntries(limit: Int): List<ClassCacheEntity>

    @Query("DELETE FROM class_cache_entries WHERE cacheKey = :cacheKey")
    suspend fun deleteByKey(cacheKey: String)

    @Query("SELECT * FROM class_cache_entries WHERE projectId = :projectId")
    suspend fun getEntriesForProject(projectId: String): List<ClassCacheEntity>

    @Query("DELETE FROM class_cache_entries WHERE projectId = :projectId")
    suspend fun deleteByProject(projectId: String)

    @Query("SELECT * FROM class_cache_entries")
    suspend fun getAllEntries(): List<ClassCacheEntity>

    @Query("DELETE FROM class_cache_entries")
    suspend fun deleteAll()
}
