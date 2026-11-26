package com.jadec.shinuan.ecc.ui.components

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jadec.shinuan.ecc.data.prefs.EngineSettings
import com.jadec.shinuan.ecc.engine.DeviceMemorySnapshot
import com.jadec.shinuan.ecc.engine.IndexingProgress
import com.jadec.shinuan.ecc.ui.theme.JaDecColors
import com.jadec.shinuan.ecc.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

fun formatByteSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

@Composable
fun MemoryTelemetryChip(
    memory: DeviceMemorySnapshot,
    cacheBytes: Long,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val statusColor = when {
        memory.lowMemoryPressure || memory.heapRatio > 0.85f -> JaDecColors.CoralError
        memory.isLowRamDevice -> JaDecColors.AmberSyntax
        else -> JaDecColors.EmeraldSecondary
    }
    Surface(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag("memory_telemetry_button"),
        shape = RoundedCornerShape(10.dp),
        color = JaDecColors.SlateElevated,
        border = BorderStroke(1.dp, JaDecColors.SlateBorder)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Text(
                text = "RAM ${memory.usedHeapMb}/${memory.maxHeapMb}MB",
                style = MaterialTheme.typography.labelMedium,
                color = JaDecColors.TextPrimary
            )
            Text(
                text = "• GZIP ${formatByteSize(cacheBytes)}",
                style = MaterialTheme.typography.labelMedium,
                color = JaDecColors.CyanPrimary
            )
        }
    }
}

@Composable
fun IndexingStatusBanner(
    progress: IndexingProgress,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(visible = progress !is IndexingProgress.Idle, modifier = modifier) {
        when (progress) {
            is IndexingProgress.Idle -> Unit
            is IndexingProgress.Failed -> {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = JaDecColors.CoralContainer,
                    border = BorderStroke(1.dp, JaDecColors.CoralError.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = "Kesalahan",
                            tint = JaDecColors.CoralError
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Gagal Mengindeks APK",
                                style = MaterialTheme.typography.titleSmall,
                                color = JaDecColors.TextPrimary
                            )
                            Text(
                                text = progress.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = JaDecColors.TextSecondary
                            )
                        }
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.testTag("dismiss_indexing_error")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Tutup pesan galat",
                                tint = JaDecColors.TextPrimary
                            )
                        }
                    }
                }
            }
            else -> {
                val (title, subtitle, fraction) = when (progress) {
                    is IndexingProgress.CopyingApk -> {
                        val total = progress.totalBytes
                        val f = if (total != null && total > 0L) {
                            (progress.copiedBytes.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                        } else null
                        val sub = if (total != null && total > 0L) {
                            "${formatByteSize(progress.copiedBytes)} / ${formatByteSize(total)}"
                        } else {
                            "${formatByteSize(progress.copiedBytes)} disalin (maks 200 MB)"
                        }
                        Triple("Streaming Stream APK", sub, f)
                    }
                    is IndexingProgress.ReadingMetadata ->
                        Triple("Membaca ZIP & Manifest", progress.displayName, null)
                    is IndexingProgress.ScanningDex -> {
                        val f = if (progress.totalDex > 0) {
                            (progress.currentDex.toFloat() / progress.totalDex.toFloat()).coerceIn(0f, 1f)
                        } else null
                        Triple(
                            "Memindai ${progress.dexName} (${progress.currentDex}/${progress.totalDex})",
                            "${progress.classesIndexed} kelas terindeks ke SQLite (hemat RAM)",
                            f
                        )
                    }
                    is IndexingProgress.ScanningFlutter -> Triple(
                        "Memindai Snapshot Flutter",
                        "${progress.buildMode} • ${progress.entryPath}",
                        null
                    )
                    is IndexingProgress.ExportingZip -> {
                        val f = if (progress.total > 0) {
                            (progress.current.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f)
                        } else null
                        Triple(
                            "Menyimpan ZIP ke ./JaDec",
                            "${progress.zipName} (${progress.current}/${progress.total})",
                            f
                        )
                    }
                    is IndexingProgress.Completed ->
                        Triple("Indeks Selesai", "Membuka Explorer...", 1f)
                    is IndexingProgress.Idle,
                    is IndexingProgress.Failed -> Triple("", "", null)
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("indexing_progress_card"),
                    shape = RoundedCornerShape(14.dp),
                    color = JaDecColors.SlateElevated,
                    border = BorderStroke(1.dp, JaDecColors.CyanPrimary.copy(alpha = 0.45f))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = JaDecColors.CyanPrimary
                                )
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = JaDecColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(
                                onClick = onCancel,
                                modifier = Modifier.testTag("cancel_indexing_button")
                            ) {
                                Text("Batalkan", color = JaDecColors.CoralError)
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        if (fraction != null) {
                            val animProgress by animateFloatAsState(targetValue = fraction, label = "dexProgress")
                            LinearProgressIndicator(
                                progress = { animProgress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = JaDecColors.CyanPrimary,
                                trackColor = JaDecColors.SlateDeepBg
                            )
                        } else {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = JaDecColors.CyanPrimary,
                                trackColor = JaDecColors.SlateDeepBg
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun InstalledAppIcon(
    packageName: String,
    contentDescription: String,
    modifier: Modifier = Modifier,
    apkPath: String = "",
    fallbackToFolderIcon: Boolean = false
) {
    val context = LocalContext.current
    val bitmap by produceState<Bitmap?>(initialValue = null, packageName, apkPath) {
        value = withContext(Dispatchers.IO) {
            fun drawableToBitmap(drawable: Drawable): Bitmap {
                return if (drawable is BitmapDrawable && drawable.bitmap != null) {
                    drawable.bitmap
                } else {
                    val w = drawable.intrinsicWidth.coerceIn(48, 128)
                    val h = drawable.intrinsicHeight.coerceIn(48, 128)
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, w, h)
                    drawable.draw(canvas)
                    bmp
                }
            }

            // 1. Try installed package icon
            val installedBmp = runCatching {
                drawableToBitmap(context.packageManager.getApplicationIcon(packageName))
            }.getOrNull()
            if (installedBmp != null) return@withContext installedBmp

            // 2. Try reading original icon from APK file (PackageArchiveInfo or mipmap/drawable png/webp)
            if (apkPath.isNotBlank()) {
                val apkFile = java.io.File(apkPath)
                if (apkFile.exists()) {
                    val archiveBmp = runCatching {
                        val pkgInfo = context.packageManager.getPackageArchiveInfo(apkPath, 0)
                        val appInfo = pkgInfo?.applicationInfo ?: return@runCatching null
                        appInfo.sourceDir = apkPath
                        appInfo.publicSourceDir = apkPath
                        drawableToBitmap(appInfo.loadIcon(context.packageManager))
                    }.getOrNull()
                    if (archiveBmp != null) return@withContext archiveBmp

                    val zipIconBmp = runCatching {
                        java.util.zip.ZipFile(apkFile).use { zip ->
                            val preferred = listOf("xxxhdpi", "xxhdpi", "xhdpi", "hdpi", "mdpi")
                            val candidates = zip.entries().asSequence()
                                .filter { !it.isDirectory }
                                .map { it.name }
                                .filter { name ->
                                    (name.startsWith("res/mipmap") || name.startsWith("res/drawable")) &&
                                        (name.endsWith(".png", true) || name.endsWith(".webp", true)) &&
                                        (name.contains("ic_launcher", true) || name.contains("app_icon", true)) &&
                                        !name.contains("background", true)
                                }
                                .toList()
                                .sortedBy { name ->
                                    val densityRank = preferred.indexOfFirst { name.contains(it, true) }
                                        .let { if (it == -1) 99 else it }
                                    val launcherExact = if (name.contains("ic_launcher.", true)) 0 else 1
                                    launcherExact * 100 + densityRank
                                }
                            val chosen = candidates.firstOrNull() ?: return@runCatching null
                            zip.getInputStream(zip.getEntry(chosen)).use { stream ->
                                android.graphics.BitmapFactory.decodeStream(stream)
                            }
                        }
                    }.getOrNull()
                    if (zipIconBmp != null) return@withContext zipIconBmp
                }
            }
            null
        }
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap!!.asImageBitmap(),
            contentDescription = contentDescription,
            modifier = modifier
                .size(42.dp)
                .clip(RoundedCornerShape(10.dp))
        )
    } else {
        Box(
            modifier = modifier
                .size(42.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (fallbackToFolderIcon) JaDecColors.CyanContainer else JaDecColors.SlateElevated)
                .border(1.dp, JaDecColors.SlateBorder, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (fallbackToFolderIcon) Icons.Outlined.FolderOpen else Icons.Outlined.Android,
                contentDescription = contentDescription,
                tint = if (fallbackToFolderIcon) JaDecColors.CyanPrimary else JaDecColors.EmeraldSecondary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryControlBottomSheet(
    memory: DeviceMemorySnapshot,
    settings: EngineSettings,
    totalCacheBytes: Long,
    cachedEntryCount: Int,
    onDismiss: () -> Unit,
    onSelectBudgetMb: (Int) -> Unit,
    onToggleLowRamMode: (Boolean) -> Unit,
    onFontSizeChange: (Int) -> Unit,
    onPickExportFolder: () -> Unit,
    onResetExportFolder: () -> Unit,
    onClearCache: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = JaDecColors.SlateSurface,
        contentColor = JaDecColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Memory,
                    contentDescription = null,
                    tint = JaDecColors.CyanPrimary
                )
                Column {
                    Text(
                        text = "Kontrol Memori & Cache GZIP",
                        style = MaterialTheme.typography.headlineSmall
                    )
                    Text(
                        text = "Mesin hybrid untuk APK < 200 MB di perangkat hemat RAM",
                        style = MaterialTheme.typography.bodySmall,
                        color = JaDecColors.TextSecondary
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = JaDecColors.SlateDeepBg,
                border = BorderStroke(1.dp, JaDecColors.SlateBorder)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Heap JVM Aktif", style = MaterialTheme.typography.bodyMedium, color = JaDecColors.TextSecondary)
                        Text(
                            "${memory.usedHeapMb} MB / ${memory.maxHeapMb} MB",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelMedium,
                            color = JaDecColors.CyanPrimary
                        )
                    }
                    LinearProgressIndicator(
                        progress = { memory.heapRatio },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = if (memory.heapRatio > 0.8f) JaDecColors.CoralError else JaDecColors.EmeraldSecondary,
                        trackColor = JaDecColors.SlateElevated
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("RAM Sistem Tersedia", style = MaterialTheme.typography.bodySmall, color = JaDecColors.TextSecondary)
                        Text(
                            "${memory.availSystemRamMb} MB / ${memory.totalSystemRamMb} MB",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelMedium,
                            color = JaDecColors.TextPrimary
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Cache GZIP Tersimpan", style = MaterialTheme.typography.bodySmall, color = JaDecColors.TextSecondary)
                        Text(
                            "${formatByteSize(totalCacheBytes)} ($cachedEntryCount file)",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelMedium,
                            color = JaDecColors.EmeraldSecondary
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.SdStorage, contentDescription = null, tint = JaDecColors.CyanPrimary, modifier = Modifier.size(18.dp))
                    Text("Batas Cache Kelas Terkompresi (LRU)", style = MaterialTheme.typography.titleSmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(32, 64, 128, 256).forEach { mb ->
                        val selected = settings.cacheBudgetMb == mb
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectBudgetMb(mb) },
                            label = { Text("$mb MB", fontFamily = JetBrainsMonoFontFamily) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = JaDecColors.CyanContainer,
                                selectedLabelColor = JaDecColors.CyanPrimary
                            ),
                            modifier = Modifier.testTag("cache_budget_${mb}")
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Outlined.Speed, contentDescription = null, tint = JaDecColors.EmeraldSecondary)
                    Column {
                        Text("Mode Hemat RAM Ketat", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Batasi worker latar ke 1 thread & jeda antar kelas",
                            style = MaterialTheme.typography.bodySmall,
                            color = JaDecColors.TextSecondary
                        )
                    }
                }
                Switch(
                    checked = settings.lowRamStrictMode,
                    onCheckedChange = onToggleLowRamMode,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = JaDecColors.OnEmerald,
                        checkedTrackColor = JaDecColors.EmeraldSecondary
                    ),
                    modifier = Modifier.testTag("low_ram_mode_switch")
                )
            }

            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Ukuran Font Editor Kode", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "${settings.codeFontSizeSp} sp",
                        fontFamily = JetBrainsMonoFontFamily,
                        color = JaDecColors.CyanPrimary
                    )
                }
                Slider(
                    value = settings.codeFontSizeSp.toFloat(),
                    onValueChange = { onFontSizeChange(it.toInt()) },
                    valueRange = 10f..18f,
                    steps = 7,
                    colors = SliderDefaults.colors(
                        thumbColor = JaDecColors.CyanPrimary,
                        activeTrackColor = JaDecColors.CyanPrimary
                    )
                )
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = JaDecColors.SlateDeepBg,
                border = BorderStroke(1.dp, JaDecColors.SlateBorder)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            tint = JaDecColors.EmeraldSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text("Folder Output ZIP (./JaDec)", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(
                        text = if (settings.customExportLabel.isNotBlank()) {
                            "Aktif: ${settings.customExportLabel}"
                        } else {
                            "Otomatis: Download/JaDec/"
                        },
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.CyanPrimary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickExportFolder,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .testTag("pick_export_folder_button"),
                            border = BorderStroke(1.dp, JaDecColors.CyanPrimary.copy(alpha = 0.6f))
                        ) {
                            Text("Pilih Folder ./JaDec", color = JaDecColors.CyanPrimary)
                        }
                        if (settings.customExportTreeUri.isNotBlank()) {
                            TextButton(
                                onClick = onResetExportFolder,
                                modifier = Modifier
                                    .height(42.dp)
                                    .testTag("reset_export_folder_button")
                            ) {
                                Text("Default", color = JaDecColors.TextSecondary)
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = JaDecColors.SlateBorder)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onClearCache,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("clear_all_cache_button"),
                    border = BorderStroke(1.dp, JaDecColors.CoralError.copy(alpha = 0.6f))
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CleaningServices,
                        contentDescription = null,
                        tint = JaDecColors.CoralError,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Bersihkan Cache", color = JaDecColors.CoralError)
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = JaDecColors.CyanPrimary,
                        contentColor = JaDecColors.OnCyan
                    )
                ) {
                    Text("Selesai", fontWeight = FontWeight.SemiBold)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
