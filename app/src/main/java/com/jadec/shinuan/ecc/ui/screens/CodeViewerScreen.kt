package com.jadec.shinuan.ecc.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.WrapText
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jadec.shinuan.ecc.engine.DecompileFormat
import com.jadec.shinuan.ecc.engine.SyntaxHighlighter
import com.jadec.shinuan.ecc.ui.model.CodeLoadState
import com.jadec.shinuan.ecc.ui.model.CodeViewerTarget
import com.jadec.shinuan.ecc.ui.theme.JaDecColors
import com.jadec.shinuan.ecc.ui.theme.JetBrainsMonoFontFamily
import kotlinx.coroutines.launch

@Composable
fun CodeViewerScreen(
    target: CodeViewerTarget?,
    loadState: CodeLoadState,
    searchQuery: String,
    fontSizeSp: Int,
    wordWrapEnabled: Boolean,
    showBackButton: Boolean,
    onBack: () -> Unit,
    onSwitchFormat: (DecompileFormat) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleWordWrap: (Boolean) -> Unit,
    onCopyCode: (String) -> Unit,
    onShareCode: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (target == null) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .background(JaDecColors.SlateDeepBg),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(24.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Code,
                    contentDescription = null,
                    tint = JaDecColors.CyanPrimary,
                    modifier = Modifier.size(36.dp)
                )
                Text(
                    text = "Pilih file untuk melihat kode",
                    style = MaterialTheme.typography.titleMedium,
                    color = JaDecColors.TextPrimary
                )
            }
        }
        return
    }

    var searchVisible by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val currentFormat = when (loadState) {
        is CodeLoadState.Ready -> loadState.format
        is CodeLoadState.Loading -> loadState.format
        else -> when (target) {
            is CodeViewerTarget.XmlResource -> DecompileFormat.XML
            is CodeViewerTarget.FlutterLibrary -> DecompileFormat.DART
            is CodeViewerTarget.FlutterAsset -> DecompileFormat.DART
            is CodeViewerTarget.DexClass -> DecompileFormat.JAVA
        }
    }

    val matchLineIndices = remember(loadState, searchQuery) {
        if (loadState is CodeLoadState.Ready && searchQuery.isNotBlank()) {
            loadState.lines.mapIndexedNotNull { idx, line ->
                if (line.contains(searchQuery, ignoreCase = true)) idx else null
            }
        } else {
            emptyList()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(JaDecColors.SlateDeepBg)
    ) {
        Surface(
            color = JaDecColors.SlateSurface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (showBackButton) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("code_viewer_back_button")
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
                            text = target.title,
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.titleSmall,
                            color = JaDecColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = target.subtitle,
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = JaDecColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (target is CodeViewerTarget.DexClass) {
                        val nextFmt = if (currentFormat == DecompileFormat.JAVA) DecompileFormat.SMALI else DecompileFormat.JAVA
                        FormatTogglePill(
                            label = if (currentFormat == DecompileFormat.JAVA) "Java" else "Smali",
                            onClick = { onSwitchFormat(nextFmt) },
                            tag = "format_toggle_pill"
                        )
                    } else if (target is CodeViewerTarget.FlutterLibrary) {
                        val nextFmt = if (currentFormat == DecompileFormat.DART) DecompileFormat.SNAPSHOT else DecompileFormat.DART
                        FormatTogglePill(
                            label = if (currentFormat == DecompileFormat.DART) "Dart" else "ELF/AOT",
                            onClick = { onSwitchFormat(nextFmt) },
                            tag = "format_toggle_pill"
                        )
                    }

                    IconButton(
                        onClick = { searchVisible = !searchVisible },
                        modifier = Modifier.testTag("toggle_code_search_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = "Cari",
                            tint = if (searchVisible) JaDecColors.CyanPrimary else JaDecColors.TextSecondary
                        )
                    }
                    IconButton(
                        onClick = { onToggleWordWrap(!wordWrapEnabled) },
                        modifier = Modifier.testTag("toggle_word_wrap_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.WrapText,
                            contentDescription = "Bungkus baris",
                            tint = if (wordWrapEnabled) JaDecColors.CyanPrimary else JaDecColors.TextSecondary
                        )
                    }
                    if (loadState is CodeLoadState.Ready) {
                        IconButton(
                            onClick = { onCopyCode(loadState.rawText) },
                            modifier = Modifier.testTag("copy_code_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ContentCopy,
                                contentDescription = "Salin",
                                tint = JaDecColors.TextSecondary
                            )
                        }
                        IconButton(
                            onClick = onShareCode,
                            modifier = Modifier.testTag("share_code_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Share,
                                contentDescription = "Bagikan",
                                tint = JaDecColors.CyanPrimary
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = searchVisible) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = onSearchQueryChange,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("code_in_file_search_input"),
                            placeholder = { Text("Cari teks di file...") },
                            singleLine = true,
                            trailingIcon = {
                                if (searchQuery.isNotEmpty()) {
                                    IconButton(onClick = { onSearchQueryChange("") }) {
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
                        if (matchLineIndices.isNotEmpty()) {
                            Surface(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        scope.launch {
                                            listState.animateScrollToItem(matchLineIndices.first())
                                        }
                                    }
                                    .testTag("jump_first_match_button"),
                                shape = RoundedCornerShape(8.dp),
                                color = JaDecColors.CyanContainer
                            ) {
                                Text(
                                    text = "${matchLineIndices.size}",
                                    fontFamily = JetBrainsMonoFontFamily,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = JaDecColors.CyanPrimary,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = JaDecColors.SlateBorder)
            }
        }

        when (loadState) {
            is CodeLoadState.Idle -> Unit
            is CodeLoadState.Loading -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = JaDecColors.CyanPrimary)
                }
            }
            is CodeLoadState.Error -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = loadState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = JaDecColors.CoralError,
                        modifier = Modifier.padding(24.dp)
                    )
                }
            }
            is CodeLoadState.Ready -> {
                val horizontalScroll = rememberScrollState()
                val gutterWidth = (loadState.lines.size.toString().length * 9 + 18).coerceAtLeast(38).dp

                BoxWithConstraints(
                    modifier = Modifier.fillMaxSize()
                ) {
                    val viewportWidth = maxWidth
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (wordWrapEnabled) Modifier else Modifier.horizontalScroll(horizontalScroll)
                            )
                    ) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .then(
                                    if (wordWrapEnabled) Modifier.fillMaxSize()
                                    else Modifier.widthIn(min = viewportWidth).fillMaxHeight()
                                )
                                .testTag("code_lines_list"),
                            contentPadding = PaddingValues(vertical = 8.dp, horizontal = 4.dp)
                        ) {
                            itemsIndexed(loadState.lines) { idx, line ->
                                val highlighted = remember(line, loadState.format, searchQuery) {
                                    val base = SyntaxHighlighter.highlightLine(line, loadState.format)
                                    if (searchQuery.isBlank()) base
                                    else SyntaxHighlighter.highlightSearchMatch(base, line, searchQuery)
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 1.5.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        text = "${idx + 1}",
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontSize = (fontSizeSp - 1).sp,
                                        color = JaDecColors.TextMuted,
                                        textAlign = TextAlign.End,
                                        modifier = Modifier
                                            .width(gutterWidth)
                                            .padding(end = 10.dp)
                                    )
                                    Text(
                                        text = highlighted,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontSize = fontSizeSp.sp,
                                        lineHeight = (fontSizeSp + 6).sp,
                                        color = JaDecColors.TextPrimary,
                                        softWrap = wordWrapEnabled
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FormatTogglePill(
    label: String,
    onClick: () -> Unit,
    tag: String
) {
    Surface(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .testTag(tag),
        shape = RoundedCornerShape(8.dp),
        color = JaDecColors.CyanContainer,
        border = BorderStroke(1.dp, JaDecColors.CyanPrimary.copy(alpha = 0.5f))
    ) {
        Text(
            text = label,
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = JaDecColors.CyanPrimary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}
