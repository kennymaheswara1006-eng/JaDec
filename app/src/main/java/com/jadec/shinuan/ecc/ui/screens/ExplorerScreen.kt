package com.jadec.shinuan.ecc.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jadec.shinuan.ecc.data.db.ApkProjectEntity
import com.jadec.shinuan.ecc.data.db.ApkResourceEntity
import com.jadec.shinuan.ecc.data.db.DexClassEntity
import com.jadec.shinuan.ecc.data.db.FlutterLibraryEntity
import com.jadec.shinuan.ecc.data.db.PackageSummaryTuple
import com.jadec.shinuan.ecc.engine.DecompileFormat
import com.jadec.shinuan.ecc.ui.components.formatByteSize
import com.jadec.shinuan.ecc.ui.theme.JaDecColors
import com.jadec.shinuan.ecc.ui.theme.JetBrainsMonoFontFamily
import kotlinx.serialization.json.Json

private enum class ExplorerNode {
    ROOT,
    JAVA_PACKAGES,
    JAVA_CLASSES,
    FLUTTER_PACKAGES,
    FLUTTER_FILES,
    RESOURCES,
    APK_INFO
}

@Composable
fun ExplorerScreen(
    project: ApkProjectEntity?,
    classSearchQuery: String,
    selectedPackageFilter: String,
    packageSummaries: List<PackageSummaryTuple>,
    filteredClasses: List<DexClassEntity>,
    flutterSearchQuery: String,
    selectedFlutterPackage: String,
    flutterPackages: List<PackageSummaryTuple>,
    filteredFlutterLibraries: List<FlutterLibraryEntity>,
    resourceSearchQuery: String,
    filteredResources: List<ApkResourceEntity>,
    projectCachedCount: Int,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onClassSearchChange: (String) -> Unit,
    onSelectPackage: (String) -> Unit,
    onOpenClass: (DexClassEntity, DecompileFormat) -> Unit,
    onFlutterSearchChange: (String) -> Unit,
    onSelectFlutterPackage: (String) -> Unit,
    onOpenFlutterLibrary: (FlutterLibraryEntity, DecompileFormat) -> Unit,
    onResourceSearchChange: (String) -> Unit,
    onOpenXmlResource: (String) -> Unit,
    onOpenFlutterAsset: (String) -> Unit,
    onOpenManifest: () -> Unit,
    onShareZip: (ApkProjectEntity) -> Unit,
    onExportZip: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    if (project == null) {
        Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = "Pilih proyek APK terlebih dahulu.",
                style = MaterialTheme.typography.bodyMedium,
                color = JaDecColors.TextSecondary
            )
        }
        return
    }

    var currentNode by rememberSaveable(project.id) { mutableStateOf(ExplorerNode.ROOT) }
    var searchExpanded by rememberSaveable(project.id) { mutableStateOf(false) }

    val stepBack: () -> Unit = {
        when (currentNode) {
            ExplorerNode.JAVA_CLASSES -> {
                onSelectPackage("")
                currentNode = ExplorerNode.JAVA_PACKAGES
            }
            ExplorerNode.FLUTTER_FILES -> {
                onSelectFlutterPackage("")
                currentNode = ExplorerNode.FLUTTER_PACKAGES
            }
            ExplorerNode.JAVA_PACKAGES,
            ExplorerNode.FLUTTER_PACKAGES,
            ExplorerNode.RESOURCES,
            ExplorerNode.APK_INFO -> {
                searchExpanded = false
                onClassSearchChange("")
                onFlutterSearchChange("")
                onResourceSearchChange("")
                currentNode = ExplorerNode.ROOT
            }
            ExplorerNode.ROOT -> onBack()
        }
    }

    BackHandler(enabled = currentNode != ExplorerNode.ROOT) {
        stepBack()
    }

    val breadcrumb = when (currentNode) {
        ExplorerNode.ROOT -> project.packageName
        ExplorerNode.JAVA_PACKAGES -> "/java"
        ExplorerNode.JAVA_CLASSES -> "/java/${selectedPackageFilter}"
        ExplorerNode.FLUTTER_PACKAGES -> "/flutter"
        ExplorerNode.FLUTTER_FILES -> "/flutter/${selectedFlutterPackage}"
        ExplorerNode.RESOURCES -> "/res & assets"
        ExplorerNode.APK_INFO -> "/info"
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Simple show-java style TopAppBar
        Surface(
            color = JaDecColors.SlateSurface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showBackButton || currentNode != ExplorerNode.ROOT) {
                        IconButton(
                            onClick = stepBack,
                            modifier = Modifier.testTag("explorer_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Kembali",
                                tint = JaDecColors.TextPrimary
                            )
                        }
                    } else {
                        Spacer(Modifier.width(12.dp))
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = project.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = JaDecColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = breadcrumb,
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = JaDecColors.CyanPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (currentNode != ExplorerNode.APK_INFO) {
                        IconButton(
                            onClick = { searchExpanded = !searchExpanded },
                            modifier = Modifier.testTag("explorer_search_toggle")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Search,
                                contentDescription = "Cari",
                                tint = if (searchExpanded) JaDecColors.CyanPrimary else JaDecColors.TextSecondary
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = searchExpanded && currentNode != ExplorerNode.APK_INFO) {
                    val activeQuery = when (currentNode) {
                        ExplorerNode.FLUTTER_PACKAGES, ExplorerNode.FLUTTER_FILES -> flutterSearchQuery
                        ExplorerNode.RESOURCES -> resourceSearchQuery
                        else -> classSearchQuery
                    }
                    OutlinedTextField(
                        value = activeQuery,
                        onValueChange = { q ->
                            when (currentNode) {
                                ExplorerNode.FLUTTER_PACKAGES, ExplorerNode.FLUTTER_FILES -> onFlutterSearchChange(q)
                                ExplorerNode.RESOURCES -> onResourceSearchChange(q)
                                else -> {
                                    if (currentNode == ExplorerNode.ROOT && q.isNotBlank()) {
                                        if (project.isFlutterApp && project.totalClasses == 0) {
                                            currentNode = ExplorerNode.FLUTTER_PACKAGES
                                            onFlutterSearchChange(q)
                                            return@OutlinedTextField
                                        }
                                        currentNode = ExplorerNode.JAVA_PACKAGES
                                    }
                                    onClassSearchChange(q)
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .testTag("explorer_search_input"),
                        placeholder = { Text("Cari kelas, file .dart, atau resource...") },
                        singleLine = true,
                        trailingIcon = {
                            if (activeQuery.isNotEmpty()) {
                                IconButton(
                                    onClick = {
                                        onClassSearchChange("")
                                        onFlutterSearchChange("")
                                        onResourceSearchChange("")
                                    }
                                ) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Hapus")
                                }
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = JaDecColors.CyanPrimary,
                            unfocusedBorderColor = JaDecColors.SlateBorder,
                            focusedContainerColor = JaDecColors.SlateDeepBg,
                            unfocusedContainerColor = JaDecColors.SlateDeepBg
                        )
                    )
                }

                HorizontalDivider(color = JaDecColors.SlateBorder)
            }
        }

        // File / Folder List
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 4.dp)
        ) {
            when (currentNode) {
                ExplorerNode.ROOT -> {
                    item {
                        ExplorerEntryRow(
                            icon = Icons.Outlined.Description,
                            iconTint = JaDecColors.AmberSyntax,
                            title = "AndroidManifest.xml",
                            subtitle = "Dekode biner XML manifest aplikasi",
                            onClick = onOpenManifest,
                            tag = "root_manifest_row"
                        )
                    }
                    item {
                        ExplorerEntryRow(
                            icon = Icons.Outlined.Folder,
                            iconTint = JaDecColors.CyanPrimary,
                            title = "java",
                            subtitle = "${project.totalClasses} kelas • ${project.dexCount} DEX (Java & Smali)",
                            onClick = { currentNode = ExplorerNode.JAVA_PACKAGES },
                            tag = "root_java_folder"
                        )
                    }
                    if (project.isFlutterApp) {
                        item {
                            ExplorerEntryRow(
                                icon = Icons.Outlined.Android,
                                iconTint = JaDecColors.EmeraldSecondary,
                                title = "flutter",
                                subtitle = "${project.flutterDartLibsCount} library Dart • ${project.flutterMode}",
                                onClick = { currentNode = ExplorerNode.FLUTTER_PACKAGES },
                                tag = "root_flutter_folder"
                            )
                        }
                    }
                    item {
                        ExplorerEntryRow(
                            icon = Icons.Outlined.Folder,
                            iconTint = JaDecColors.CyanPrimary,
                            title = "res & assets",
                            subtitle = "Layout XML, resource, Flutter assets & native libs",
                            onClick = { currentNode = ExplorerNode.RESOURCES },
                            tag = "root_resources_folder"
                        )
                    }
                    item {
                        ExplorerEntryRow(
                            icon = Icons.Outlined.Info,
                            iconTint = JaDecColors.TextSecondary,
                            title = "info",
                            subtitle = "Versi ${project.versionName} • ${formatByteSize(project.apkSizeBytes)} • Izin aplikasi",
                            onClick = { currentNode = ExplorerNode.APK_INFO },
                            tag = "root_info_row"
                        )
                    }
                    item {
                        ExplorerZipRow(
                            project = project,
                            onShareOrExport = {
                                if (project.exportedZipUri.isNotBlank()) onShareZip(project)
                                else onExportZip(project.id)
                            },
                            onReExport = { onExportZip(project.id) }
                        )
                    }
                }

                ExplorerNode.JAVA_PACKAGES -> {
                    if (classSearchQuery.isNotBlank()) {
                        items(filteredClasses, key = { it.id }) { item ->
                            ExplorerClassRow(
                                item = item,
                                onOpenJava = { onOpenClass(item, DecompileFormat.JAVA) },
                                onOpenSmali = { onOpenClass(item, DecompileFormat.SMALI) }
                            )
                        }
                    } else {
                        items(packageSummaries, key = { it.packagePath }) { pkg ->
                            ExplorerEntryRow(
                                icon = Icons.Outlined.Folder,
                                iconTint = JaDecColors.CyanPrimary,
                                title = pkg.packagePath,
                                subtitle = "${pkg.classCount} kelas",
                                onClick = {
                                    onSelectPackage(pkg.packagePath)
                                    currentNode = ExplorerNode.JAVA_CLASSES
                                },
                                tag = "package_row_${pkg.packagePath}"
                            )
                        }
                    }
                }

                ExplorerNode.JAVA_CLASSES -> {
                    items(filteredClasses, key = { it.id }) { item ->
                        ExplorerClassRow(
                            item = item,
                            onOpenJava = { onOpenClass(item, DecompileFormat.JAVA) },
                            onOpenSmali = { onOpenClass(item, DecompileFormat.SMALI) }
                        )
                    }
                }

                ExplorerNode.FLUTTER_PACKAGES -> {
                    if (flutterSearchQuery.isNotBlank()) {
                        items(filteredFlutterLibraries, key = { it.id }) { lib ->
                            ExplorerFlutterRow(
                                library = lib,
                                onOpenDart = { onOpenFlutterLibrary(lib, DecompileFormat.DART) },
                                onOpenSnapshot = { onOpenFlutterLibrary(lib, DecompileFormat.SNAPSHOT) }
                            )
                        }
                    } else {
                        items(flutterPackages, key = { it.packagePath }) { pkg ->
                            ExplorerEntryRow(
                                icon = Icons.Outlined.Folder,
                                iconTint = JaDecColors.EmeraldSecondary,
                                title = pkg.packagePath,
                                subtitle = "${pkg.classCount} file .dart",
                                onClick = {
                                    onSelectFlutterPackage(pkg.packagePath)
                                    currentNode = ExplorerNode.FLUTTER_FILES
                                },
                                tag = "flutter_pkg_${pkg.packagePath}"
                            )
                        }
                    }
                }

                ExplorerNode.FLUTTER_FILES -> {
                    items(filteredFlutterLibraries, key = { it.id }) { lib ->
                        ExplorerFlutterRow(
                            library = lib,
                            onOpenDart = { onOpenFlutterLibrary(lib, DecompileFormat.DART) },
                            onOpenSnapshot = { onOpenFlutterLibrary(lib, DecompileFormat.SNAPSHOT) }
                        )
                    }
                }

                ExplorerNode.RESOURCES -> {
                    items(filteredResources, key = { it.id }) { res ->
                        val isXmlOpenable = res.category in setOf("MANIFEST", "LAYOUT", "XML")
                        val isFlutterTextAsset = res.category == "FLUTTER_ASSET" && (
                            res.entryPath.endsWith(".json", true) ||
                                res.entryPath.endsWith(".bin", true) ||
                                res.entryPath.endsWith(".txt", true) ||
                                res.entryPath.endsWith(".yaml", true) ||
                                res.entryPath.endsWith("NOTICES", true) ||
                                res.entryPath.endsWith("NOTICES.Z", true)
                            )
                        val clickable = isXmlOpenable || isFlutterTextAsset
                        ExplorerEntryRow(
                            icon = if (clickable) Icons.Outlined.Description else Icons.Outlined.Folder,
                            iconTint = if (clickable) JaDecColors.CyanPrimary else JaDecColors.TextMuted,
                            title = res.entryPath,
                            subtitle = "${res.category} • ${formatByteSize(res.uncompressedSize)}",
                            onClick = {
                                if (isXmlOpenable) onOpenXmlResource(res.entryPath)
                                else if (isFlutterTextAsset) onOpenFlutterAsset(res.entryPath)
                            },
                            enabled = clickable,
                            tag = "resource_row_${res.entryPath}"
                        )
                    }
                }

                ExplorerNode.APK_INFO -> {
                    item {
                        ApkInfoContent(project = project, projectCachedCount = projectCachedCount)
                    }
                }
            }
        }
    }
}

@Composable
private fun ExplorerEntryRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tag: String
) {
    Surface(
        color = JaDecColors.SlateDeepBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(tag)
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.bodyMedium,
                        color = JaDecColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (enabled) {
                    Icon(
                        imageVector = Icons.Outlined.ChevronRight,
                        contentDescription = null,
                        tint = JaDecColors.TextMuted
                    )
                }
            }
            HorizontalDivider(
                color = JaDecColors.SlateBorder.copy(alpha = 0.45f),
                modifier = Modifier.padding(start = 52.dp)
            )
        }
    }
}

@Composable
private fun ExplorerClassRow(
    item: DexClassEntity,
    onOpenJava: () -> Unit,
    onOpenSmali: () -> Unit
) {
    Surface(
        color = JaDecColors.SlateDeepBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenJava)
            .testTag("class_row_${item.className}")
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Code,
                    contentDescription = null,
                    tint = JaDecColors.CyanPrimary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "${item.className}.java",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.bodyMedium,
                        color = JaDecColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${item.dexEntryName} • ${item.methodCount} metode",
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.TextSecondary
                    )
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = JaDecColors.EmeraldContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(onClick = onOpenSmali)
                        .testTag("open_smali_${item.className}")
                ) {
                    Text(
                        text = "Smali",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.EmeraldSecondary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
            HorizontalDivider(
                color = JaDecColors.SlateBorder.copy(alpha = 0.45f),
                modifier = Modifier.padding(start = 48.dp)
            )
        }
    }
}

@Composable
private fun ExplorerFlutterRow(
    library: FlutterLibraryEntity,
    onOpenDart: () -> Unit,
    onOpenSnapshot: () -> Unit
) {
    Surface(
        color = JaDecColors.SlateDeepBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenDart)
            .testTag("flutter_lib_${library.fileName}")
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Code,
                    contentDescription = null,
                    tint = JaDecColors.EmeraldSecondary,
                    modifier = Modifier.size(20.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = library.fileName,
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.bodyMedium,
                        color = JaDecColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${library.symbolCount} simbol Dart",
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.TextSecondary
                    )
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = JaDecColors.CyanContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(onClick = onOpenSnapshot)
                        .testTag("open_snapshot_${library.fileName}")
                ) {
                    Text(
                        text = "ELF/AOT",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.CyanPrimary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
            HorizontalDivider(
                color = JaDecColors.SlateBorder.copy(alpha = 0.45f),
                modifier = Modifier.padding(start = 48.dp)
            )
        }
    }
}

@Composable
private fun ApkInfoContent(
    project: ApkProjectEntity,
    projectCachedCount: Int
) {
    val permissions = remember(project.permissionsJson) {
        runCatching { Json.decodeFromString<List<String>>(project.permissionsJson) }
            .getOrDefault(emptyList())
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        InfoLine("Nama", project.displayName)
        InfoLine("Package", project.packageName)
        InfoLine("Versi", "${project.versionName} (${project.versionCode})")
        InfoLine("SDK", "Min ${project.minSdk} / Target ${project.targetSdk}")
        InfoLine("Ukuran", formatByteSize(project.apkSizeBytes))
        InfoLine("DEX", "${project.dexCount} file • ${project.totalClasses} kelas")
        if (project.isFlutterApp) {
            InfoLine("Flutter", "${project.flutterMode} (${project.flutterAbi})")
            InfoLine("Dart Libs", "${project.flutterDartLibsCount} library")
        }
        InfoLine("Cache GZIP", "$projectCachedCount file tersimpan")
        if (project.exportedZipName.isNotBlank()) {
            InfoLine("File ZIP", project.exportedZipLocation)
            InfoLine("Ukuran ZIP", formatByteSize(project.exportedZipSizeBytes))
        }

        HorizontalDivider(color = JaDecColors.SlateBorder, modifier = Modifier.padding(vertical = 4.dp))
        Text(
            text = "Izin Aplikasi (${permissions.size})",
            style = MaterialTheme.typography.titleSmall,
            color = JaDecColors.TextPrimary
        )
        if (permissions.isEmpty()) {
            Text("Tidak ada izin terdeklarasi.", style = MaterialTheme.typography.bodySmall, color = JaDecColors.TextSecondary)
        } else {
            permissions.forEach { perm ->
                Text(
                    text = perm,
                    fontFamily = JetBrainsMonoFontFamily,
                    style = MaterialTheme.typography.labelSmall,
                    color = JaDecColors.TextSecondary
                )
            }
        }
    }
}

@Composable
private fun ExplorerZipRow(
    project: ApkProjectEntity,
    onShareOrExport: () -> Unit,
    onReExport: () -> Unit
) {
    val hasZip = project.exportedZipUri.isNotBlank()
    Surface(
        color = JaDecColors.SlateDeepBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onShareOrExport)
            .testTag("root_zip_row")
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.FolderZip,
                    contentDescription = null,
                    tint = JaDecColors.EmeraldSecondary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (hasZip) project.exportedZipName else "Ekspor Hasil ke ZIP (./JaDec)",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.bodyMedium,
                        color = JaDecColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (hasZip) {
                            "${project.exportedZipLocation} • ${formatByteSize(project.exportedZipSizeBytes)}"
                        } else {
                            "Ketuk untuk menyimpan paket ZIP di ./JaDec"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.CyanPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = JaDecColors.CyanContainer,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable(onClick = onReExport)
                        .testTag("reexport_zip_button")
                ) {
                    Text(
                        text = if (hasZip) "Perbarui" else "Simpan ZIP",
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.CyanPrimary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
            HorizontalDivider(
                color = JaDecColors.SlateBorder.copy(alpha = 0.45f),
                modifier = Modifier.padding(start = 52.dp)
            )
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = JaDecColors.TextSecondary)
        Text(
            text = value,
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelMedium,
            color = JaDecColors.TextPrimary,
            fontWeight = FontWeight.Medium
        )
    }
}
