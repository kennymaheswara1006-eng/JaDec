package com.jadec.shinuan.ecc.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.jadec.shinuan.ecc.ui.components.IndexingStatusBanner
import com.jadec.shinuan.ecc.ui.components.MemoryControlBottomSheet
import com.jadec.shinuan.ecc.ui.screens.AppPickerScreen
import com.jadec.shinuan.ecc.ui.screens.CodeViewerScreen
import com.jadec.shinuan.ecc.ui.screens.ExplorerScreen
import com.jadec.shinuan.ecc.ui.screens.HomeScreen
import com.jadec.shinuan.ecc.ui.theme.JaDecColors
import com.jadec.shinuan.ecc.ui.theme.JaDecTheme
import com.jadec.shinuan.ecc.ui.viewmodel.JaDecViewModel
import kotlinx.serialization.Serializable

@Serializable
data object RouteHome

@Serializable
data object RouteAppPicker

@Serializable
data class RouteExplorer(val projectId: String)

@Serializable
data object RouteCodeViewer

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JaDecApp(viewModel: JaDecViewModel) {
    JaDecTheme {
        val context = LocalContext.current
        val navController = rememberNavController()
        val snackbarHostState = remember { SnackbarHostState() }
        var showMemorySheet by remember { mutableStateOf(false) }
        var showSourcePickerSheet by remember { mutableStateOf(false) }

        val settings by viewModel.settings.collectAsStateWithLifecycle()
        val memory by viewModel.memorySnapshot.collectAsStateWithLifecycle()
        val totalCacheBytes by viewModel.totalCacheBytes.collectAsStateWithLifecycle()
        val cachedEntryCount by viewModel.cachedEntryCount.collectAsStateWithLifecycle()
        val recentProjects by viewModel.recentProjects.collectAsStateWithLifecycle()
        val installedApps by viewModel.filteredInstalledApps.collectAsStateWithLifecycle()
        val appsLoading by viewModel.appsLoading.collectAsStateWithLifecycle()
        val appSearchQuery by viewModel.appSearchQuery.collectAsStateWithLifecycle()
        val showSystemApps by viewModel.showSystemApps.collectAsStateWithLifecycle()
        val indexingProgress by viewModel.indexingProgress.collectAsStateWithLifecycle()

        val activeProject by viewModel.activeProject.collectAsStateWithLifecycle()
        val activeProjectCachedCount by viewModel.activeProjectCachedCount.collectAsStateWithLifecycle()
        val classSearchQuery by viewModel.classSearchQuery.collectAsStateWithLifecycle()
        val selectedPackageFilter by viewModel.selectedPackageFilter.collectAsStateWithLifecycle()
        val packageSummaries by viewModel.packageSummaries.collectAsStateWithLifecycle()
        val filteredClasses by viewModel.filteredClasses.collectAsStateWithLifecycle()
        val flutterSearchQuery by viewModel.flutterSearchQuery.collectAsStateWithLifecycle()
        val selectedFlutterPackage by viewModel.selectedFlutterPackage.collectAsStateWithLifecycle()
        val flutterPackages by viewModel.flutterPackages.collectAsStateWithLifecycle()
        val filteredFlutterLibraries by viewModel.filteredFlutterLibraries.collectAsStateWithLifecycle()
        val resourceSearchQuery by viewModel.resourceSearchQuery.collectAsStateWithLifecycle()
        val filteredResources by viewModel.filteredResources.collectAsStateWithLifecycle()

        val codeTarget by viewModel.codeTarget.collectAsStateWithLifecycle()
        val codeLoadState by viewModel.codeLoadState.collectAsStateWithLifecycle()
        val codeSearchQuery by viewModel.codeSearchQuery.collectAsStateWithLifecycle()

        val apkPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                viewModel.importApkFromUri(uri)
            }
        }

        val launchApkPicker = {
            apkPickerLauncher.launch(
                arrayOf(
                    "application/vnd.android.package-archive",
                    "application/octet-stream",
                    "*/*"
                )
            )
        }

        val exportFolderPickerLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree()
        ) { treeUri ->
            if (treeUri != null) {
                viewModel.setCustomExportFolder(treeUri)
            }
        }

        LaunchedEffect(Unit) {
            viewModel.snackbarMessages.collect { msg ->
                snackbarHostState.showSnackbar(msg)
            }
        }

        LaunchedEffect(Unit) {
            viewModel.openProjectNavigation.collect { projectId ->
                navController.navigate(RouteExplorer(projectId)) {
                    launchSingleTop = true
                }
            }
        }

        val backStackEntry by navController.currentBackStackEntryAsState()
        val currentRoute = backStackEntry?.destination?.route.orEmpty()
        val isOnHome = currentRoute.contains("RouteHome") || currentRoute.isEmpty()

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(JaDecColors.SlateDeepBg)
        ) {
            val isExpandedWidth = maxWidth >= 840.dp

            Scaffold(
                containerColor = JaDecColors.SlateDeepBg,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                topBar = {
                    if (isOnHome) {
                        SimpleHomeTopBar(
                            onOpenSettings = { showMemorySheet = true }
                        )
                    }
                },
                floatingActionButton = {
                    if (isOnHome) {
                        FloatingActionButton(
                            onClick = { showSourcePickerSheet = true },
                            containerColor = JaDecColors.CyanPrimary,
                            contentColor = JaDecColors.OnCyan,
                            modifier = Modifier.testTag("home_add_fab")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = "Pilih aplikasi atau file APK"
                            )
                        }
                    }
                }
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    IndexingStatusBanner(
                        progress = indexingProgress,
                        onCancel = viewModel::cancelIndexing,
                        onDismissError = viewModel::dismissIndexingError
                    )

                    NavHost(
                        navController = navController,
                        startDestination = RouteHome,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        composable<RouteHome> {
                            HomeScreen(
                                recentProjects = recentProjects,
                                onPickApkClick = launchApkPicker,
                                onOpenAppPickerClick = {
                                    viewModel.refreshInstalledApps()
                                    navController.navigate(RouteAppPicker) { launchSingleTop = true }
                                },
                                onOpenProject = { viewModel.openProject(it.id) },
                                onDeleteProject = viewModel::deleteProject
                            )
                        }

                        composable<RouteAppPicker> {
                            AppPickerScreen(
                                installedApps = installedApps,
                                isLoading = appsLoading,
                                searchQuery = appSearchQuery,
                                showSystemApps = showSystemApps,
                                onBack = { navController.popBackStack() },
                                onSearchChange = viewModel::updateAppSearchQuery,
                                onToggleSystemApps = viewModel::toggleShowSystemApps,
                                onRefresh = viewModel::refreshInstalledApps,
                                onSelectApp = { app ->
                                    navController.popBackStack()
                                    viewModel.indexInstalledApp(app)
                                }
                            )
                        }

                        composable<RouteExplorer> {
                            val openCodeAction: () -> Unit = {
                                if (!isExpandedWidth) {
                                    navController.navigate(RouteCodeViewer) {
                                        launchSingleTop = true
                                    }
                                }
                            }

                            val copyCodeAction: (String) -> Unit = { text ->
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("JaDec Code", text))
                                viewModel.notifyMessage("Kode disalin ke papan klip.")
                            }

                            val shareCodeAction: () -> Unit = {
                                viewModel.buildShareIntentForCurrentCode()?.let { shareIntent ->
                                    context.startActivity(Intent.createChooser(shareIntent, "Bagikan File Dekompilasi"))
                                }
                            }

                            val shareZipAction: (com.jadec.shinuan.ecc.data.db.ApkProjectEntity) -> Unit = { project ->
                                viewModel.buildShareZipIntent(project)?.let { shareIntent ->
                                    context.startActivity(Intent.createChooser(shareIntent, "Bagikan / Buka ZIP ${project.exportedZipName}"))
                                } ?: viewModel.notifyMessage("File ZIP belum tersedia.")
                            }

                            if (isExpandedWidth) {
                                Row(modifier = Modifier.fillMaxSize()) {
                                    ExplorerScreen(
                                        project = activeProject,
                                        classSearchQuery = classSearchQuery,
                                        selectedPackageFilter = selectedPackageFilter,
                                        packageSummaries = packageSummaries,
                                        filteredClasses = filteredClasses,
                                        flutterSearchQuery = flutterSearchQuery,
                                        selectedFlutterPackage = selectedFlutterPackage,
                                        flutterPackages = flutterPackages,
                                        filteredFlutterLibraries = filteredFlutterLibraries,
                                        resourceSearchQuery = resourceSearchQuery,
                                        filteredResources = filteredResources,
                                        projectCachedCount = activeProjectCachedCount,
                                        showBackButton = true,
                                        onBack = { navController.popBackStack() },
                                        onClassSearchChange = viewModel::updateClassSearchQuery,
                                        onSelectPackage = viewModel::selectPackageFilter,
                                        onOpenClass = { cls, fmt ->
                                            viewModel.openClassInViewer(cls, fmt)
                                        },
                                        onFlutterSearchChange = viewModel::updateFlutterSearchQuery,
                                        onSelectFlutterPackage = viewModel::selectFlutterPackageFilter,
                                        onOpenFlutterLibrary = { lib, fmt ->
                                            viewModel.openFlutterLibraryInViewer(lib, fmt)
                                        },
                                        onResourceSearchChange = viewModel::updateResourceSearchQuery,
                                        onOpenXmlResource = { entry ->
                                            activeProject?.let { viewModel.openXmlInViewer(it.id, entry) }
                                        },
                                        onOpenFlutterAsset = { entry ->
                                            activeProject?.let { viewModel.openFlutterAssetInViewer(it.id, entry) }
                                        },
                                        onOpenManifest = {
                                            activeProject?.let { viewModel.openManifestInViewer(it.id) }
                                        },
                                        onShareZip = shareZipAction,
                                        onExportZip = viewModel::exportProjectZip,
                                        modifier = Modifier
                                            .weight(0.42f)
                                            .fillMaxHeight()
                                    )
                                    VerticalDivider(color = JaDecColors.SlateBorder)
                                    CodeViewerScreen(
                                        target = codeTarget,
                                        loadState = codeLoadState,
                                        searchQuery = codeSearchQuery,
                                        fontSizeSp = settings.codeFontSizeSp,
                                        wordWrapEnabled = settings.wordWrapEnabled,
                                        showBackButton = false,
                                        onBack = {},
                                        onSwitchFormat = viewModel::switchCodeFormat,
                                        onSearchQueryChange = viewModel::updateCodeSearchQuery,
                                        onToggleWordWrap = viewModel::setWordWrapEnabled,
                                        onCopyCode = copyCodeAction,
                                        onShareCode = shareCodeAction,
                                        modifier = Modifier
                                            .weight(0.58f)
                                            .fillMaxHeight()
                                    )
                                }
                            } else {
                                ExplorerScreen(
                                    project = activeProject,
                                    classSearchQuery = classSearchQuery,
                                    selectedPackageFilter = selectedPackageFilter,
                                    packageSummaries = packageSummaries,
                                    filteredClasses = filteredClasses,
                                    flutterSearchQuery = flutterSearchQuery,
                                    selectedFlutterPackage = selectedFlutterPackage,
                                    flutterPackages = flutterPackages,
                                    filteredFlutterLibraries = filteredFlutterLibraries,
                                    resourceSearchQuery = resourceSearchQuery,
                                    filteredResources = filteredResources,
                                    projectCachedCount = activeProjectCachedCount,
                                    showBackButton = true,
                                    onBack = { navController.popBackStack() },
                                    onClassSearchChange = viewModel::updateClassSearchQuery,
                                    onSelectPackage = viewModel::selectPackageFilter,
                                    onOpenClass = { cls, fmt ->
                                        viewModel.openClassInViewer(cls, fmt)
                                        openCodeAction()
                                    },
                                    onFlutterSearchChange = viewModel::updateFlutterSearchQuery,
                                    onSelectFlutterPackage = viewModel::selectFlutterPackageFilter,
                                    onOpenFlutterLibrary = { lib, fmt ->
                                        viewModel.openFlutterLibraryInViewer(lib, fmt)
                                        openCodeAction()
                                    },
                                    onResourceSearchChange = viewModel::updateResourceSearchQuery,
                                    onOpenXmlResource = { entry ->
                                        activeProject?.let {
                                            viewModel.openXmlInViewer(it.id, entry)
                                            openCodeAction()
                                        }
                                    },
                                    onOpenFlutterAsset = { entry ->
                                        activeProject?.let {
                                            viewModel.openFlutterAssetInViewer(it.id, entry)
                                            openCodeAction()
                                        }
                                    },
                                    onOpenManifest = {
                                        activeProject?.let {
                                            viewModel.openManifestInViewer(it.id)
                                            openCodeAction()
                                        }
                                    },
                                    onShareZip = shareZipAction,
                                    onExportZip = viewModel::exportProjectZip
                                )
                            }
                        }

                        composable<RouteCodeViewer> {
                            CodeViewerScreen(
                                target = codeTarget,
                                loadState = codeLoadState,
                                searchQuery = codeSearchQuery,
                                fontSizeSp = settings.codeFontSizeSp,
                                wordWrapEnabled = settings.wordWrapEnabled,
                                showBackButton = true,
                                onBack = { navController.popBackStack() },
                                onSwitchFormat = viewModel::switchCodeFormat,
                                onSearchQueryChange = viewModel::updateCodeSearchQuery,
                                onToggleWordWrap = viewModel::setWordWrapEnabled,
                                onCopyCode = { text ->
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    clipboard.setPrimaryClip(ClipData.newPlainText("JaDec Code", text))
                                    viewModel.notifyMessage("Kode disalin ke papan klip.")
                                },
                                onShareCode = {
                                    viewModel.buildShareIntentForCurrentCode()?.let { shareIntent ->
                                        context.startActivity(Intent.createChooser(shareIntent, "Bagikan File Dekompilasi"))
                                    }
                                }
                            )
                        }
                    }
                }
            }

            if (showSourcePickerSheet) {
                ModalBottomSheet(
                    onDismissRequest = { showSourcePickerSheet = false },
                    containerColor = JaDecColors.SlateSurface,
                    contentColor = JaDecColors.TextPrimary
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(bottom = 16.dp)
                    ) {
                        Text(
                            text = "Pilih Sumber APK",
                            style = MaterialTheme.typography.titleMedium,
                            color = JaDecColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                        )
                        HorizontalDivider(color = JaDecColors.SlateBorder)
                        SourcePickerOptionRow(
                            icon = Icons.Outlined.Android,
                            iconTint = JaDecColors.CyanPrimary,
                            title = "Pilih dari Aplikasi Terpasang",
                            subtitle = "Inspeksi aplikasi yang sudah terinstal di perangkat",
                            onClick = {
                                showSourcePickerSheet = false
                                viewModel.refreshInstalledApps()
                                navController.navigate(RouteAppPicker) { launchSingleTop = true }
                            },
                            tag = "sheet_pick_installed_app"
                        )
                        SourcePickerOptionRow(
                            icon = Icons.Outlined.FolderOpen,
                            iconTint = JaDecColors.EmeraldSecondary,
                            title = "Pilih File APK dari Penyimpanan",
                            subtitle = "Buka file .apk hingga 200 MB dari penyimpanan",
                            onClick = {
                                showSourcePickerSheet = false
                                launchApkPicker()
                            },
                            tag = "sheet_pick_apk_file"
                        )
                    }
                }
            }

            if (showMemorySheet) {
                MemoryControlBottomSheet(
                    memory = memory,
                    settings = settings,
                    totalCacheBytes = totalCacheBytes,
                    cachedEntryCount = cachedEntryCount,
                    onDismiss = { showMemorySheet = false },
                    onSelectBudgetMb = viewModel::setCacheBudgetMb,
                    onToggleLowRamMode = viewModel::setLowRamStrictMode,
                    onFontSizeChange = viewModel::setCodeFontSizeSp,
                    onPickExportFolder = { exportFolderPickerLauncher.launch(null) },
                    onResetExportFolder = viewModel::resetCustomExportFolder,
                    onClearCache = viewModel::clearAllCache
                )
            }
        }
    }
}

@Composable
private fun SimpleHomeTopBar(onOpenSettings: () -> Unit) {
    Surface(
        color = JaDecColors.SlateSurface,
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(JaDecColors.CyanContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "{ }",
                            style = MaterialTheme.typography.labelMedium,
                            color = JaDecColors.CyanPrimary,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "JaDec",
                        style = MaterialTheme.typography.headlineSmall,
                        color = JaDecColors.TextPrimary
                    )
                }

                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("memory_telemetry_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = "Pengaturan memori dan cache",
                        tint = JaDecColors.TextSecondary
                    )
                }
            }
            HorizontalDivider(color = JaDecColors.SlateBorder)
        }
    }
}

@Composable
private fun SourcePickerOptionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: androidx.compose.ui.graphics.Color,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    tag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(26.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, color = JaDecColors.TextPrimary)
            Text(text = subtitle, style = MaterialTheme.typography.bodySmall, color = JaDecColors.TextSecondary)
        }
    }
}
