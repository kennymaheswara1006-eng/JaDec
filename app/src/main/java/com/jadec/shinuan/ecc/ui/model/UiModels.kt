package com.jadec.shinuan.ecc.ui.model

import com.jadec.shinuan.ecc.engine.DecompileFormat

enum class HomeTab {
    WORKSPACE,
    INSTALLED_APPS
}

enum class ExplorerTab {
    CLASSES,
    FLUTTER,
    RESOURCES,
    SUMMARY
}

sealed interface CodeViewerTarget {
    val projectId: String
    val title: String
    val subtitle: String

    data class DexClass(
        override val projectId: String,
        val descriptor: String,
        val dexEntryName: String,
        val className: String,
        val packagePath: String
    ) : CodeViewerTarget {
        override val title: String = className
        override val subtitle: String = "$packagePath • $dexEntryName"
    }

    data class FlutterLibrary(
        override val projectId: String,
        val libraryUri: String,
        val packageName: String,
        val fileName: String,
        val sourceEntryPath: String
    ) : CodeViewerTarget {
        override val title: String = fileName
        override val subtitle: String = libraryUri
    }

    data class XmlResource(
        override val projectId: String,
        val entryPath: String
    ) : CodeViewerTarget {
        override val title: String = entryPath.substringAfterLast('/')
        override val subtitle: String = entryPath
    }

    data class FlutterAsset(
        override val projectId: String,
        val entryPath: String
    ) : CodeViewerTarget {
        override val title: String = entryPath.substringAfterLast('/')
        override val subtitle: String = entryPath
    }
}

sealed interface CodeLoadState {
    data object Idle : CodeLoadState
    data class Loading(val format: DecompileFormat) : CodeLoadState
    data class Ready(
        val format: DecompileFormat,
        val lines: List<String>,
        val rawText: String,
        val fromGzipCache: Boolean,
        val durationMs: Long
    ) : CodeLoadState
    data class Error(val message: String) : CodeLoadState
}

data class PreCacheProgress(
    val packagePath: String,
    val completed: Int,
    val total: Int,
    val isRunning: Boolean
)
