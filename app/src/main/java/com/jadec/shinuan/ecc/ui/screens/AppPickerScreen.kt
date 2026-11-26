package com.jadec.shinuan.ecc.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jadec.shinuan.ecc.engine.InstalledAppItem
import com.jadec.shinuan.ecc.ui.components.InstalledAppIcon
import com.jadec.shinuan.ecc.ui.components.formatByteSize
import com.jadec.shinuan.ecc.ui.theme.JaDecColors
import com.jadec.shinuan.ecc.ui.theme.JetBrainsMonoFontFamily

@Composable
fun AppPickerScreen(
    installedApps: List<InstalledAppItem>,
    isLoading: Boolean,
    searchQuery: String,
    showSystemApps: Boolean,
    onBack: () -> Unit,
    onSearchChange: (String) -> Unit,
    onToggleSystemApps: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onSelectApp: (InstalledAppItem) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.fillMaxSize()) {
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
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("app_picker_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Kembali",
                            tint = JaDecColors.TextPrimary
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Pilih Aplikasi",
                            style = MaterialTheme.typography.titleMedium,
                            color = JaDecColors.TextPrimary
                        )
                        Text(
                            text = "${installedApps.size} aplikasi tersedia",
                            style = MaterialTheme.typography.labelSmall,
                            color = JaDecColors.TextSecondary
                        )
                    }
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("refresh_installed_apps")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Muat ulang",
                            tint = JaDecColors.CyanPrimary
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = onSearchChange,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("installed_app_search_input"),
                        placeholder = { Text("Cari aplikasi atau package...") },
                        leadingIcon = {
                            Icon(Icons.Outlined.Search, contentDescription = null, tint = JaDecColors.TextSecondary)
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { onSearchChange("") }) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Hapus")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = JaDecColors.CyanPrimary,
                            unfocusedBorderColor = JaDecColors.SlateBorder,
                            focusedContainerColor = JaDecColors.SlateDeepBg,
                            unfocusedContainerColor = JaDecColors.SlateDeepBg
                        )
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = showSystemApps,
                        onClick = { onToggleSystemApps(!showSystemApps) },
                        label = { Text("Aplikasi Sistem") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = JaDecColors.CyanContainer,
                            selectedLabelColor = JaDecColors.CyanPrimary
                        ),
                        modifier = Modifier.testTag("toggle_system_apps")
                    )
                }
                HorizontalDivider(color = JaDecColors.SlateBorder)
            }
        }

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = JaDecColors.CyanPrimary)
            }
        } else if (installedApps.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Tidak ada aplikasi ditemukan.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = JaDecColors.TextSecondary
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 4.dp)
            ) {
                items(installedApps, key = { it.packageName }) { app ->
                    Surface(
                        color = JaDecColors.SlateDeepBg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectApp(app) }
                            .testTag("installed_app_${app.packageName}")
                    ) {
                        Column {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                InstalledAppIcon(
                                    packageName = app.packageName,
                                    contentDescription = app.appName
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = app.appName,
                                        style = MaterialTheme.typography.titleSmall,
                                        color = JaDecColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = app.packageName,
                                        fontFamily = JetBrainsMonoFontFamily,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = JaDecColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = formatByteSize(app.apkSizeBytes),
                                        fontFamily = JetBrainsMonoFontFamily,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (app.isWithinLimit) JaDecColors.EmeraldSecondary else JaDecColors.CoralError
                                    )
                                    Text(
                                        text = "v${app.versionName}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = JaDecColors.TextMuted,
                                        maxLines = 1
                                    )
                                }
                            }
                            HorizontalDivider(
                                color = JaDecColors.SlateBorder.copy(alpha = 0.5f),
                                modifier = Modifier.padding(start = 72.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
