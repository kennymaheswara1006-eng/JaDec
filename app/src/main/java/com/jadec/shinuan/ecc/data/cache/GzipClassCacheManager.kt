package com.jadec.shinuan.ecc.data.cache

import android.content.Context
import android.util.LruCache
import com.jadec.shinuan.ecc.data.db.ClassCacheDao
import com.jadec.shinuan.ecc.data.db.ClassCacheEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class GzipClassCacheManager(
    context: Context,
    private val cacheDao: ClassCacheDao
) {
    private val cacheDir = File(context.cacheDir, "decompiled_cache").apply { mkdirs() }
    private val mutex = Mutex()

    // Tiny bounded L1 memory cache (max 6 recently viewed files, capped at 512 KB total chars)
    private val memoryCache = object : LruCache<String, String>(512 * 1024) {
        override fun sizeOf(key: String, value: String): Int = value.length * 2
    }

    val totalCacheBytesFlow: Flow<Long> = cacheDao.observeTotalCacheBytes()
    val cachedCountFlow: Flow<Int> = cacheDao.observeCachedCount()

    fun observeProjectCachedCount(projectId: String): Flow<Int> =
        cacheDao.observeProjectCachedCount(projectId)

    fun buildKey(projectId: String, descriptor: String, format: String): String =
        "$projectId|$descriptor|$format"

    suspend fun getCached(
        projectId: String,
        descriptor: String,
        format: String
    ): String? = withContext(Dispatchers.IO) {
        val key = buildKey(projectId, descriptor, format)
        memoryCache.get(key)?.let { inMem ->
            cacheDao.touchEntry(key, System.currentTimeMillis())
            return@withContext inMem
        }

        val entry = cacheDao.getEntry(key) ?: return@withContext null
        val gzFile = File(entry.filePath)
        if (!gzFile.exists()) {
            cacheDao.deleteByKey(key)
            return@withContext null
        }

        val text = runCatching {
            GZIPInputStream(FileInputStream(gzFile).buffered(16 * 1024)).use { gis ->
                val buffer = ByteArray(16 * 1024)
                val out = ByteArrayOutputStream()
                while (true) {
                    val read = gis.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }.getOrNull()

        if (text != null) {
            memoryCache.put(key, text)
            cacheDao.touchEntry(key, System.currentTimeMillis())
        } else {
            gzFile.delete()
            cacheDao.deleteByKey(key)
        }
        text
    }

    suspend fun getProjectCachedPathsMap(
        projectId: String,
        format: String
    ): Map<String, String> = withContext(Dispatchers.IO) {
        cacheDao.getEntriesForProject(projectId)
            .asSequence()
            .filter { it.format == format }
            .associate { it.descriptor to it.filePath }
    }

    fun readCachedGzFile(filePath: String): String? {
        val gzFile = File(filePath)
        if (!gzFile.exists()) return null
        return runCatching {
            GZIPInputStream(FileInputStream(gzFile).buffered(16 * 1024)).use { gis ->
                val buffer = ByteArray(16 * 1024)
                val out = ByteArrayOutputStream()
                while (true) {
                    val read = gis.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                }
                out.toString(Charsets.UTF_8.name())
            }
        }.getOrNull()
    }

    suspend fun putCached(
        projectId: String,
        descriptor: String,
        format: String,
        content: String,
        budgetBytes: Long
    ) = withContext(Dispatchers.IO) {
        val key = buildKey(projectId, descriptor, format)
        memoryCache.put(key, content)

        mutex.withLock {
            val hashedName = sha256Short(key) + ".gz"
            val gzFile = File(cacheDir, hashedName)
            GZIPOutputStream(FileOutputStream(gzFile).buffered(16 * 1024)).use { gos ->
                gos.write(content.toByteArray(Charsets.UTF_8))
            }
            val sizeBytes = gzFile.length()
            cacheDao.upsertEntry(
                ClassCacheEntity(
                    cacheKey = key,
                    projectId = projectId,
                    descriptor = descriptor,
                    format = format,
                    filePath = gzFile.absolutePath,
                    compressedSizeBytes = sizeBytes,
                    lastAccessedAt = System.currentTimeMillis()
                )
            )
            evictToBudgetLocked(budgetBytes)
        }
    }

    suspend fun enforceBudget(budgetBytes: Long) = withContext(Dispatchers.IO) {
        mutex.withLock {
            evictToBudgetLocked(budgetBytes)
        }
    }

    private suspend fun evictToBudgetLocked(budgetBytes: Long) {
        var total = cacheDao.getTotalCacheBytes()
        if (total <= budgetBytes) return

        var safetyCounter = 0
        while (total > budgetBytes && safetyCounter < 200) {
            val oldest = cacheDao.getOldestEntries(25)
            if (oldest.isEmpty()) break
            for (entry in oldest) {
                if (total <= budgetBytes) break
                File(entry.filePath).delete()
                memoryCache.remove(entry.cacheKey)
                cacheDao.deleteByKey(entry.cacheKey)
                total = (total - entry.compressedSizeBytes).coerceAtLeast(0L)
            }
            safetyCounter++
        }
    }

    suspend fun clearProjectCache(projectId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val entries = cacheDao.getEntriesForProject(projectId)
            for (entry in entries) {
                File(entry.filePath).delete()
                memoryCache.remove(entry.cacheKey)
            }
            cacheDao.deleteByProject(projectId)
        }
    }

    suspend fun clearAllCache() = withContext(Dispatchers.IO) {
        mutex.withLock {
            memoryCache.evictAll()
            cacheDir.listFiles()?.forEach { it.delete() }
            cacheDao.deleteAll()
        }
    }

    fun trimMemory() {
        memoryCache.evictAll()
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }
}
