package com.jadec.shinuan.ecc.engine

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

data class DeviceMemorySnapshot(
    val usedHeapMb: Int,
    val maxHeapMb: Int,
    val availSystemRamMb: Long,
    val totalSystemRamMb: Long,
    val isLowRamDevice: Boolean,
    val lowMemoryPressure: Boolean
) {
    val heapRatio: Float
        get() = if (maxHeapMb > 0) (usedHeapMb.toFloat() / maxHeapMb).coerceIn(0f, 1f) else 0f
}

class MemoryTelemetry(context: Context) {
    private val activityManager =
        context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    fun snapshot(): DeviceMemorySnapshot {
        val runtime = Runtime.getRuntime()
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        val maxBytes = runtime.maxMemory()

        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)

        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availRamMb = memInfo.availMem / (1024L * 1024L)
        val lowRamDevice = activityManager.isLowRamDevice || totalRamMb <= 3200L

        return DeviceMemorySnapshot(
            usedHeapMb = (usedBytes / (1024L * 1024L)).toInt(),
            maxHeapMb = (maxBytes / (1024L * 1024L)).toInt(),
            availSystemRamMb = availRamMb,
            totalSystemRamMb = totalRamMb,
            isLowRamDevice = lowRamDevice,
            lowMemoryPressure = memInfo.lowMemory
        )
    }

    fun observeTelemetry(intervalMs: Long = 2000L): Flow<DeviceMemorySnapshot> = flow {
        while (true) {
            emit(snapshot())
            delay(intervalMs)
        }
    }
}
