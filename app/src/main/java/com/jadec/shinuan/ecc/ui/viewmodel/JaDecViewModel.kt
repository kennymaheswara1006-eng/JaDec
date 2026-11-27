package com.jadec.shinuan.ecc.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jadec.shinuan.ecc.data.cache.GzipClassCacheManager
import com.jadec.shinuan.ecc.data.db.ApkProjectEntity
import com.jadec.shinuan.ecc.data.db.ApkResourceEntity
import com.jadec.shinuan.ecc.data.db.DexClassEntity
import com.jadec.shinuan.ecc.data.db.FlutterLibraryEntity
import com.jadec.shinuan.ecc.data.db.JaDecDatabase
import com.jadec.shinuan.ecc.data.db.PackageSummaryTuple
import com.jadec.shinuan.ecc.data.prefs.EnginePreferencesRepository
import com.jadec.shinuan.ecc.engine.ApkTooLargeException
import com.jadec.shinuan.ecc.engine.DecompileFormat
import com.jadec.shinuan.ecc.engine.DeviceMemorySnapshot
import com.jadec.shinuan.ecc.engine.FlutterSnapshotAnalyzer
import com.jadec.shinuan.ecc.engine.IndexingProgress
import com.jadec.shinuan.ecc.engine.InstalledAppItem
import com.jadec.shinuan.ecc.engine.InstalledAppsScanner
import com.jadec.shinuan.ecc.engine.ManifestAndXmlDecoder
import com.jadec.shinuan.ecc.engine.MemoryTelemetry
import com.jadec.shinuan.ecc.engine.SingleClassDecompiler
import com.jadec.shinuan.ecc.engine.StreamingApkImporter
import com.jadec.shinuan.ecc.engine.StreamingApkIndexer
import com.jadec.shinuan.ecc.engine.StreamingZipExporter
import com.jadec.shinuan.ecc.ui.model.CodeLoadState
import com.jadec.shinuan.ecc.ui.model.CodeViewerTarget
import com.jadec.shinuan.ecc.ui.model.ExplorerTab
import com.jadec.shinuan.ecc.ui.model.HomeTab
import com.jadec.shinuan.ecc.ui.model.PreCacheProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class JaDecViewModel(application: Application) : AndroidViewModel(application) {

    private val db = JaDecDatabase.getInstance(application)
    private val projectDao = db.apkProjectDao()
    private val dexClassDao = db.dexClassDao()
    private val flutterLibraryDao = db.flutterLibraryDao()
    private val resourceDao = db.apkResourceDao()
    private val cacheDao = db.classCacheDao()

    private val memoryTelemetry = MemoryTelemetry(application)
    private val initialMemory = memoryTelemetry.snapshot()
    private val prefsRepo = EnginePreferencesRepository(application, initialMemory.isLowRamDevice)
    private val cacheManager = GzipClassCacheManager(application, cacheDao)
    private val apkImporter = StreamingApkImporter(application)
    private val appsScanner = InstalledAppsScanner(application)
    private val flutterAnalyzer = FlutterSnapshotAnalyzer(flutterLibraryDao)
    private val apkIndexer = StreamingApkIndexer(projectDao, dexClassDao, resourceDao, flutterAnalyzer)
    private val classDecompiler = SingleClassDecompiler()
    private val xmlDecoder = ManifestAndXmlDecoder()
    private val zipExporter = StreamingZipExporter(
        flutterLibraryDao = flutterLibraryDao,
        resourceDao = resourceDao,
        flutterAnalyzer = flutterAnalyzer,
        classDecompiler = classDecompiler,
        xmlDecoder = xmlDecoder,
        cacheManager = cacheManager
    )

    val settings = prefsRepo.settingsFlow.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        com.jadec.shinuan.ecc.data.prefs.EngineSettings(
            lowRamStrictMode = initialMemory.isLowRamDevice
        )
    )

    val memorySnapshot: StateFlow<DeviceMemorySnapshot> = memoryTelemetry
        .observeTelemetry(2000L)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), initialMemory)

    val totalCacheBytes: StateFlow<Long> = cacheManager.totalCacheBytesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    val cachedEntryCount: StateFlow<Int> = cacheManager.cachedCountFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val recentProjects: StateFlow<List<ApkProjectEntity>> = projectDao.observeAllProjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _homeTab = MutableStateFlow(HomeTab.WORKSPACE)
    val homeTab: StateFlow<HomeTab> = _homeTab.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    private val _appsLoading = MutableStateFlow(false)
    val appsLoading: StateFlow<Boolean> = _appsLoading.asStateFlow()

    private val _appSearchQuery = MutableStateFlow("")
    val appSearchQuery: StateFlow<String> = _appSearchQuery.asStateFlow()

    private val _showSystemApps = MutableStateFlow(false)
    val showSystemApps: StateFlow<Boolean> = _showSystemApps.asStateFlow()

    val filteredInstalledApps: StateFlow<List<InstalledAppItem>> = combine(
        _installedApps,
        _appSearchQuery,
        _showSystemApps
    ) { apps, query, includeSystem ->
        val q = query.trim()
        apps.filter { item ->
            (includeSystem || !item.isSystemApp) &&
                (q.isEmpty() || item.appName.contains(q, ignoreCase = true) ||
                    item.packageName.contains(q, ignoreCase = true))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _indexingProgress = MutableStateFlow<IndexingProgress>(IndexingProgress.Idle)
    val indexingProgress: StateFlow<IndexingProgress> = _indexingProgress.asStateFlow()

    private var activeIndexJob: Job? = null
    private var activeZipJob: Job? = null
    private var preCacheJob: Job? = null
    private var codeLoadJob: Job? = null
    @Volatile
    private var cachedResourceProjectId: String? = null
    @Volatile
    private var cachedResourceMap: Map<Int, String> = emptyMap()

    private suspend fun getOrLoadResourceMap(projectId: String, apkFile: File): Map<Int, String> {
        if (cachedResourceProjectId == projectId) return cachedResourceMap
        val loaded = withContext(Dispatchers.IO) { classDecompiler.loadResourceIdMap(apkFile) }
        cachedResourceProjectId = projectId
        cachedResourceMap = loaded
        return loaded
    }

    private val _selectedProjectId = MutableStateFlow<String?>(null)
    val selectedProjectId: StateFlow<String?> = _selectedProjectId.asStateFlow()

    val activeProject: StateFlow<ApkProjectEntity?> = _selectedProjectId
        .flatMapLatest { id -> if (id == null) flowOf(null) else projectDao.observeProjectById(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeProjectCachedCount: StateFlow<Int> = _selectedProjectId
        .flatMapLatest { id ->
            if (id == null) flowOf(0) else cacheManager.observeProjectCachedCount(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private val _explorerTab = MutableStateFlow(ExplorerTab.CLASSES)
    val explorerTab: StateFlow<ExplorerTab> = _explorerTab.asStateFlow()

    private val _classSearchQuery = MutableStateFlow("")
    val classSearchQuery: StateFlow<String> = _classSearchQuery.asStateFlow()

    private val _selectedPackageFilter = MutableStateFlow("")
    val selectedPackageFilter: StateFlow<String> = _selectedPackageFilter.asStateFlow()

    val packageSummaries: StateFlow<List<PackageSummaryTuple>> = combine(
        _selectedProjectId,
        _classSearchQuery
    ) { id, q -> id to q.trim() }
        .flatMapLatest { (id, q) ->
            if (id == null) flowOf(emptyList()) else dexClassDao.observePackageSummaries(id, q)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredClasses: StateFlow<List<DexClassEntity>> = combine(
        _selectedProjectId,
        _selectedPackageFilter,
        _classSearchQuery
    ) { id, pkg, q -> Triple(id, pkg, q.trim()) }
        .flatMapLatest { (id, pkg, q) ->
            if (id == null) flowOf(emptyList())
            else dexClassDao.observeClassesFiltered(id, pkg, q, limit = 350)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _flutterSearchQuery = MutableStateFlow("")
    val flutterSearchQuery: StateFlow<String> = _flutterSearchQuery.asStateFlow()

    private val _selectedFlutterPackage = MutableStateFlow("")
    val selectedFlutterPackage: StateFlow<String> = _selectedFlutterPackage.asStateFlow()

    val flutterPackages: StateFlow<List<PackageSummaryTuple>> = combine(
        _selectedProjectId,
        _flutterSearchQuery
    ) { id, q -> id to q.trim() }
        .flatMapLatest { (id, q) ->
            if (id == null) flowOf(emptyList()) else flutterLibraryDao.observeFlutterPackages(id, q)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredFlutterLibraries: StateFlow<List<FlutterLibraryEntity>> = combine(
        _selectedProjectId,
        _selectedFlutterPackage,
        _flutterSearchQuery
    ) { id, pkg, q -> Triple(id, pkg, q.trim()) }
        .flatMapLatest { (id, pkg, q) ->
            if (id == null) flowOf(emptyList())
            else flutterLibraryDao.observeFlutterLibraries(id, pkg, q)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _resourceSearchQuery = MutableStateFlow("")
    val resourceSearchQuery: StateFlow<String> = _resourceSearchQuery.asStateFlow()

    private val _resourceCategoryFilter = MutableStateFlow("ALL")
    val resourceCategoryFilter: StateFlow<String> = _resourceCategoryFilter.asStateFlow()

    val filteredResources: StateFlow<List<ApkResourceEntity>> = combine(
        _selectedProjectId,
        _resourceCategoryFilter,
        _resourceSearchQuery
    ) { id, cat, q -> Triple(id, cat, q.trim()) }
        .flatMapLatest { (id, cat, q) ->
            if (id == null) flowOf(emptyList())
            else resourceDao.observeResources(id, cat, q)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _preCacheProgress = MutableStateFlow<PreCacheProgress?>(null)
    val preCacheProgress: StateFlow<PreCacheProgress?> = _preCacheProgress.asStateFlow()

    private val _codeTarget = MutableStateFlow<CodeViewerTarget?>(null)
    val codeTarget: StateFlow<CodeViewerTarget?> = _codeTarget.asStateFlow()

    private val _codeLoadState = MutableStateFlow<CodeLoadState>(CodeLoadState.Idle)
    val codeLoadState: StateFlow<CodeLoadState> = _codeLoadState.asStateFlow()

    private val _codeSearchQuery = MutableStateFlow("")
    val codeSearchQuery: StateFlow<String> = _codeSearchQuery.asStateFlow()

    private val _snackbarMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val snackbarMessages: SharedFlow<String> = _snackbarMessages.asSharedFlow()

    private val _openProjectNavigation = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val openProjectNavigation: SharedFlow<String> = _openProjectNavigation.asSharedFlow()

    init {
        refreshInstalledApps()
    }

    fun setHomeTab(tab: HomeTab) {
        _homeTab.value = tab
        if (tab == HomeTab.INSTALLED_APPS && _installedApps.value.isEmpty()) {
            refreshInstalledApps()
        }
    }

    fun refreshInstalledApps() {
        viewModelScope.launch {
            _appsLoading.value = true
            runCatching { appsScanner.loadLaunchableApps() }
                .onSuccess { _installedApps.value = it }
                .onFailure { _snackbarMessages.tryEmit("Gagal memuat aplikasi terpasang.") }
            _appsLoading.value = false
        }
    }

    fun updateAppSearchQuery(query: String) {
        _appSearchQuery.value = query
    }

    fun toggleShowSystemApps(show: Boolean) {
        _showSystemApps.value = show
    }

    fun importApkFromUri(uri: Uri) {
        if (activeIndexJob?.isActive == true) {
            _snackbarMessages.tryEmit("Proses indeks sedang berjalan.")
            return
        }
        activeIndexJob = viewModelScope.launch {
            try {
                _indexingProgress.value = IndexingProgress.CopyingApk("Mempersiapkan APK...", 0L, null)
                val handle = apkImporter.importFromUri(uri) { copied, total ->
                    _indexingProgress.value = IndexingProgress.CopyingApk("Menyalin stream APK...", copied, total)
                }
                val existing = projectDao.getProjectById(handle.projectId)
                if (existing != null && existing.indexingComplete && File(existing.apkPath).exists()) {
                    projectDao.touchProject(existing.id, System.currentTimeMillis())
                    _indexingProgress.value = IndexingProgress.Idle
                    openProject(existing.id)
                    if (existing.exportedZipUri.isBlank()) {
                        launchBackgroundZipExport(existing)
                    }
                    return@launch
                }
                val project = apkIndexer.indexApk(handle) { progress ->
                    _indexingProgress.value = progress
                }
                _indexingProgress.value = IndexingProgress.Idle
                openProject(project.id)
                launchBackgroundZipExport(project)
            } catch (ce: CancellationException) {
                _indexingProgress.value = IndexingProgress.Idle
                _snackbarMessages.tryEmit("Proses indeks dibatalkan.")
                throw ce
            } catch (tooLarge: ApkTooLargeException) {
                _indexingProgress.value = IndexingProgress.Failed(tooLarge.message ?: "APK melebihi 200 MB.")
            } catch (t: Throwable) {
                _indexingProgress.value = IndexingProgress.Failed(
                    t.message ?: "Gagal membaca file APK."
                )
            }
        }
    }

    fun indexInstalledApp(item: InstalledAppItem) {
        if (!item.isWithinLimit) {
            _snackbarMessages.tryEmit("Ukuran ${item.appName} melebihi batas aman 200 MB.")
            return
        }
        if (activeIndexJob?.isActive == true) {
            _snackbarMessages.tryEmit("Proses indeks sedang berjalan.")
            return
        }
        activeIndexJob = viewModelScope.launch {
            try {
                val handle = apkImporter.prepareInstalledApp(item)
                val existing = projectDao.getProjectById(handle.projectId)
                if (existing != null && existing.indexingComplete && File(existing.apkPath).exists()) {
                    projectDao.touchProject(existing.id, System.currentTimeMillis())
                    _indexingProgress.value = IndexingProgress.Idle
                    openProject(existing.id)
                    if (existing.exportedZipUri.isBlank()) {
                        launchBackgroundZipExport(existing)
                    }
                    return@launch
                }
                val project = apkIndexer.indexApk(handle) { progress ->
                    _indexingProgress.value = progress
                }
                _indexingProgress.value = IndexingProgress.Idle
                openProject(project.id)
                launchBackgroundZipExport(project)
            } catch (ce: CancellationException) {
                _indexingProgress.value = IndexingProgress.Idle
                _snackbarMessages.tryEmit("Proses indeks dibatalkan.")
                throw ce
            } catch (t: Throwable) {
                _indexingProgress.value = IndexingProgress.Failed(
                    t.message ?: "Gagal mengindeks aplikasi."
                )
            }
        }
    }

    fun cancelIndexing() {
        activeIndexJob?.cancel()
        activeIndexJob = null
        activeZipJob?.cancel()
        activeZipJob = null
        _indexingProgress.value = IndexingProgress.Idle
    }

    fun dismissIndexingError() {
        if (_indexingProgress.value is IndexingProgress.Failed) {
            _indexingProgress.value = IndexingProgress.Idle
        }
    }

    fun openProject(projectId: String) {
        _selectedProjectId.value = projectId
        _selectedPackageFilter.value = ""
        _classSearchQuery.value = ""
        _selectedFlutterPackage.value = ""
        _flutterSearchQuery.value = ""
        _resourceSearchQuery.value = ""
        _resourceCategoryFilter.value = "ALL"
        viewModelScope.launch {
            val proj = projectDao.getProjectById(projectId)
            _explorerTab.value = if (proj?.isFlutterApp == true && proj.flutterDartLibsCount > 0) {
                ExplorerTab.FLUTTER
            } else {
                ExplorerTab.CLASSES
            }
            projectDao.touchProject(projectId, System.currentTimeMillis())
        }
        _openProjectNavigation.tryEmit(projectId)
    }

    fun deleteProject(project: ApkProjectEntity) {
        viewModelScope.launch {
            if (_selectedProjectId.value == project.id) {
                _selectedProjectId.value = null
            }
            cacheManager.clearProjectCache(project.id)
            dexClassDao.deleteByProject(project.id)
            flutterLibraryDao.deleteByProject(project.id)
            resourceDao.deleteByProject(project.id)
            projectDao.deleteProjectById(project.id)
            apkImporter.deleteManagedWorkspaceFile(project.apkPath, project.isInstalledSource)
            _snackbarMessages.tryEmit("Proyek ${project.displayName} dihapus.")
        }
    }

    fun setExplorerTab(tab: ExplorerTab) {
        _explorerTab.value = tab
    }

    fun updateClassSearchQuery(query: String) {
        _classSearchQuery.value = query
    }

    fun selectPackageFilter(pkg: String) {
        _selectedPackageFilter.value = pkg
    }

    fun updateFlutterSearchQuery(query: String) {
        _flutterSearchQuery.value = query
    }

    fun selectFlutterPackageFilter(pkg: String) {
        _selectedFlutterPackage.value = pkg
    }

    fun updateResourceSearchQuery(query: String) {
        _resourceSearchQuery.value = query
    }

    fun setResourceCategoryFilter(category: String) {
        _resourceCategoryFilter.value = category
    }

    fun openClassInViewer(item: DexClassEntity, initialFormat: DecompileFormat = DecompileFormat.JAVA) {
        val target = CodeViewerTarget.DexClass(
            projectId = item.projectId,
            descriptor = item.descriptor,
            dexEntryName = item.dexEntryName,
            className = item.className,
            packagePath = item.packagePath
        )
        _codeTarget.value = target
        _codeSearchQuery.value = ""
        loadCodeForTarget(target, initialFormat)
    }

    fun openFlutterLibraryInViewer(
        library: FlutterLibraryEntity,
        initialFormat: DecompileFormat = DecompileFormat.DART
    ) {
        val target = CodeViewerTarget.FlutterLibrary(
            projectId = library.projectId,
            libraryUri = library.libraryUri,
            packageName = library.packageName,
            fileName = library.fileName,
            sourceEntryPath = library.sourceEntryPath
        )
        _codeTarget.value = target
        _codeSearchQuery.value = ""
        loadCodeForTarget(target, initialFormat)
    }

    fun openManifestInViewer(projectId: String) {
        openXmlInViewer(projectId, "AndroidManifest.xml")
    }

    fun openXmlInViewer(projectId: String, entryPath: String) {
        val target = CodeViewerTarget.XmlResource(projectId = projectId, entryPath = entryPath)
        _codeTarget.value = target
        _codeSearchQuery.value = ""
        loadCodeForTarget(target, DecompileFormat.XML)
    }

    fun openFlutterAssetInViewer(projectId: String, entryPath: String) {
        val target = CodeViewerTarget.FlutterAsset(projectId = projectId, entryPath = entryPath)
        _codeTarget.value = target
        _codeSearchQuery.value = ""
        val format = if (entryPath.endsWith(".xml", ignoreCase = true)) DecompileFormat.XML else DecompileFormat.DART
        loadCodeForTarget(target, format)
    }

    fun switchCodeFormat(format: DecompileFormat) {
        val target = _codeTarget.value ?: return
        when (target) {
            is CodeViewerTarget.DexClass -> {
                if (format == DecompileFormat.JAVA || format == DecompileFormat.SMALI) {
                    loadCodeForTarget(target, format)
                }
            }
            is CodeViewerTarget.FlutterLibrary -> {
                if (format == DecompileFormat.DART || format == DecompileFormat.SNAPSHOT) {
                    loadCodeForTarget(target, format)
                }
            }
            is CodeViewerTarget.XmlResource, is CodeViewerTarget.FlutterAsset -> Unit
        }
    }

    private fun loadCodeForTarget(target: CodeViewerTarget, format: DecompileFormat) {
        codeLoadJob?.cancel()
        codeLoadJob = viewModelScope.launch {
            _codeLoadState.value = CodeLoadState.Loading(format)
            val startMs = System.currentTimeMillis()
            try {
                val project = projectDao.getProjectById(target.projectId)
                    ?: throw IllegalStateException("Proyek tidak ditemukan.")

                val cacheKeyDescriptor = when (target) {
                    is CodeViewerTarget.DexClass -> target.descriptor
                    is CodeViewerTarget.FlutterLibrary -> target.libraryUri
                    is CodeViewerTarget.XmlResource -> target.entryPath
                    is CodeViewerTarget.FlutterAsset -> target.entryPath
                }

                val cached = cacheManager.getCached(project.id, cacheKeyDescriptor, format.name)
                    ?.takeUnless { format == DecompileFormat.JAVA && it.contains("// JaDec Structural Recovery") }
                if (cached != null) {
                    val lines = withContext(Dispatchers.Default) { cached.lines() }
                    _codeLoadState.value = CodeLoadState.Ready(
                        format = format,
                        lines = lines,
                        rawText = cached,
                        fromGzipCache = true,
                        durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    )
                    return@launch
                }

                val apkFile = File(project.apkPath)
                val codeText = when (target) {
                    is CodeViewerTarget.DexClass -> {
                        val resMap = if (format == DecompileFormat.JAVA) {
                            getOrLoadResourceMap(project.id, apkFile)
                        } else emptyMap()
                        classDecompiler.decompileClass(
                            apkFile = apkFile,
                            dexEntryName = target.dexEntryName,
                            descriptor = target.descriptor,
                            format = format,
                            resourceMap = resMap
                        )
                    }
                    is CodeViewerTarget.FlutterLibrary -> {
                        val libEntity = flutterLibraryDao.findLibrary(project.id, target.libraryUri)
                            ?: throw IllegalStateException("Library Dart tidak ditemukan.")
                        flutterAnalyzer.decompileDartLibrary(
                            apkFile = apkFile,
                            library = libEntity,
                            flutterMode = project.flutterMode,
                            flutterAbi = project.flutterAbi,
                            asSnapshotView = (format == DecompileFormat.SNAPSHOT)
                        )
                    }
                    is CodeViewerTarget.XmlResource -> xmlDecoder.decodeXmlEntry(
                        apkFile = apkFile,
                        entryPath = target.entryPath
                    )
                    is CodeViewerTarget.FlutterAsset -> flutterAnalyzer.decodeFlutterAsset(
                        apkFile = apkFile,
                        entryPath = target.entryPath
                    )
                }

                val budgetBytes = settings.first().cacheBudgetMb.toLong() * 1024L * 1024L
                cacheManager.putCached(
                    projectId = project.id,
                    descriptor = cacheKeyDescriptor,
                    format = format.name,
                    content = codeText,
                    budgetBytes = budgetBytes
                )

                val lines = withContext(Dispatchers.Default) { codeText.lines() }
                _codeLoadState.value = CodeLoadState.Ready(
                    format = format,
                    lines = lines,
                    rawText = codeText,
                    fromGzipCache = false,
                    durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _codeLoadState.value = CodeLoadState.Error(
                    t.message ?: "Gagal mendekompilasi kode target."
                )
            }
        }
    }

    fun updateCodeSearchQuery(query: String) {
        _codeSearchQuery.value = query
    }

    fun preCachePackage(projectId: String, packagePath: String) {
        if (preCacheJob?.isActive == true) {
            preCacheJob?.cancel()
            _preCacheProgress.value = null
            _snackbarMessages.tryEmit("Pre-cache paket dihentikan.")
            return
        }
        preCacheJob = viewModelScope.launch {
            try {
                val project = projectDao.getProjectById(projectId) ?: return@launch
                val classes = dexClassDao.getClassesInPackage(projectId, packagePath)
                if (classes.isEmpty()) return@launch
                val budgetBytes = settings.first().cacheBudgetMb.toLong() * 1024L * 1024L
                val strictLowRam = settings.first().lowRamStrictMode
                val apkFile = File(project.apkPath)
                val resMap = getOrLoadResourceMap(projectId, apkFile)

                classes.forEachIndexed { idx, cls ->
                    _preCacheProgress.value = PreCacheProgress(
                        packagePath = packagePath,
                        completed = idx,
                        total = classes.size,
                        isRunning = true
                    )
                    val cached = cacheManager.getCached(projectId, cls.descriptor, DecompileFormat.JAVA.name)
                        ?.takeUnless { it.contains("// JaDec Structural Recovery") }
                    if (cached == null) {
                        val javaCode = runCatching {
                            classDecompiler.decompileClass(
                                apkFile = apkFile,
                                dexEntryName = cls.dexEntryName,
                                descriptor = cls.descriptor,
                                format = DecompileFormat.JAVA,
                                resourceMap = resMap
                            )
                        }.getOrNull()
                        if (javaCode != null) {
                            cacheManager.putCached(
                                projectId = projectId,
                                descriptor = cls.descriptor,
                                format = DecompileFormat.JAVA.name,
                                content = javaCode,
                                budgetBytes = budgetBytes
                            )
                        }
                    }
                    if (strictLowRam) {
                        delay(25L)
                    }
                }
                _preCacheProgress.value = null
                _snackbarMessages.tryEmit("${classes.size} kelas di $packagePath tersimpan di cache GZIP.")
            } catch (ce: CancellationException) {
                _preCacheProgress.value = null
                throw ce
            } catch (_: Throwable) {
                _preCacheProgress.value = null
            }
        }
    }

    fun buildShareIntentForCurrentCode(): Intent? {
        val target = _codeTarget.value ?: return null
        val state = _codeLoadState.value as? CodeLoadState.Ready ?: return null
        val context = getApplication<Application>()
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val ext = when (state.format) {
            DecompileFormat.JAVA -> "java"
            DecompileFormat.SMALI -> "smali"
            DecompileFormat.XML -> "xml"
            DecompileFormat.DART -> if (target is CodeViewerTarget.FlutterAsset) "txt" else "dart"
            DecompileFormat.SNAPSHOT -> "snapshot.txt"
        }
        val safeName = target.title.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val fileName = if (safeName.endsWith(".$ext")) safeName else "$safeName.$ext"
        val outFile = File(exportDir, fileName)
        outFile.writeText(state.rawText, Charsets.UTF_8)

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            outFile
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun setCacheBudgetMb(budgetMb: Int) {
        viewModelScope.launch {
            prefsRepo.setCacheBudgetMb(budgetMb)
            cacheManager.enforceBudget(budgetMb.toLong() * 1024L * 1024L)
        }
    }

    fun setLowRamStrictMode(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setLowRamStrictMode(enabled) }
    }

    fun setCodeFontSizeSp(sizeSp: Int) {
        viewModelScope.launch { prefsRepo.setCodeFontSizeSp(sizeSp) }
    }

    fun setWordWrapEnabled(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setWordWrapEnabled(enabled) }
    }

    fun clearAllCache() {
        viewModelScope.launch {
            cacheManager.clearAllCache()
            _snackbarMessages.tryEmit("Seluruh cache kelas GZIP dibersihkan.")
        }
    }

    private fun launchBackgroundZipExport(project: ApkProjectEntity) {
        activeZipJob?.cancel()
        activeZipJob = viewModelScope.launch {
            try {
                val res = exportProjectZipInternal(project)
                _indexingProgress.value = IndexingProgress.Idle
                if (res != null) {
                    _snackbarMessages.tryEmit("ZIP tersimpan di ${res.displayLocation}")
                }
            } catch (ce: CancellationException) {
                _indexingProgress.value = IndexingProgress.Idle
                throw ce
            } catch (_: Throwable) {
                _indexingProgress.value = IndexingProgress.Idle
            }
        }
    }

    fun exportProjectZip(projectId: String) {
        if (activeIndexJob?.isActive == true || activeZipJob?.isActive == true) {
            _snackbarMessages.tryEmit("Proses sedang berjalan.")
            return
        }
        activeZipJob = viewModelScope.launch {
            try {
                val project = projectDao.getProjectById(projectId) ?: return@launch
                val res = exportProjectZipInternal(project)
                _indexingProgress.value = IndexingProgress.Idle
                if (res != null) {
                    _snackbarMessages.tryEmit("ZIP diperbarui: ${res.displayLocation}")
                }
            } catch (ce: CancellationException) {
                _indexingProgress.value = IndexingProgress.Idle
                _snackbarMessages.tryEmit("Ekspor ZIP dibatalkan.")
                throw ce
            } catch (t: Throwable) {
                _indexingProgress.value = IndexingProgress.Failed(t.message ?: "Gagal membuat file ZIP.")
            }
        }
    }

    private suspend fun exportProjectZipInternal(
        project: ApkProjectEntity
    ): com.jadec.shinuan.ecc.engine.ZipExportResult? {
        val currentSettings = settings.first()
        val zipNameHint = "${project.packageName}_v${project.versionName}_JaDec.zip"
        _indexingProgress.value = IndexingProgress.ExportingZip(
            displayName = project.displayName,
            zipName = zipNameHint,
            current = 0,
            total = project.totalClasses.coerceAtLeast(1)
        )
        return runCatching {
            val result = zipExporter.exportProjectToJaDecFolder(
                context = getApplication(),
                project = project,
                customTreeUri = currentSettings.customExportTreeUri,
                lowRamStrictMode = currentSettings.lowRamStrictMode
            ) { processed, total ->
                _indexingProgress.value = IndexingProgress.ExportingZip(
                    displayName = project.displayName,
                    zipName = zipNameHint,
                    current = processed,
                    total = total
                )
            }
            projectDao.updateExportedZip(
                projectId = project.id,
                zipName = result.zipFileName,
                zipLocation = result.displayLocation,
                zipUri = result.uriString,
                zipSizeBytes = result.sizeBytes
            )
            result
        }.onFailure { err ->
            if (err is CancellationException) throw err
            _snackbarMessages.tryEmit("Indeks selesai, namun ekspor ZIP gagal: ${err.message}")
        }.getOrNull()
    }

    fun buildShareZipIntent(project: ApkProjectEntity): Intent? {
        if (project.exportedZipUri.isBlank()) return null
        val uri = Uri.parse(project.exportedZipUri)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, project.exportedZipName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun setCustomExportFolder(treeUri: Uri) {
        val context = getApplication<Application>()
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }
        val label = treeUri.lastPathSegment?.substringAfter(':')?.ifBlank { "JaDec" } ?: "JaDec"
        viewModelScope.launch {
            prefsRepo.setCustomExportFolder(treeUri.toString(), "./$label/JaDec")
            _snackbarMessages.tryEmit("Folder output diatur ke ./$label/JaDec")
        }
    }

    fun resetCustomExportFolder() {
        viewModelScope.launch {
            prefsRepo.clearCustomExportFolder()
            _snackbarMessages.tryEmit("Folder output dikembalikan ke Download/JaDec")
        }
    }

    fun onMemoryTrim() {
        cacheManager.trimMemory()
    }

    fun notifyMessage(msg: String) {
        _snackbarMessages.tryEmit(msg)
    }
}
