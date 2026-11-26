package com.jadec.shinuan.ecc.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jadec.shinuan.ecc.data.db.ApkProjectEntity
import com.jadec.shinuan.ecc.ui.components.InstalledAppIcon
import com.jadec.shinuan.ecc.ui.components.formatByteSize
import com.jadec.shinuan.ecc.ui.theme.JaDecColors
import com.jadec.shinuan.ecc.ui.theme.JetBrainsMonoFontFamily

@Composable
fun HomeScreen(
    recentProjects: List<ApkProjectEntity>,
    onPickApkClick: () -> Unit,
    onOpenAppPickerClick: () -> Unit,
    onOpenProject: (ApkProjectEntity) -> Unit,
    onDeleteProject: (ApkProjectEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    if (recentProjects.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(JaDecColors.CyanContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Android,
                        contentDescription = null,
                        tint = JaDecColors.CyanPrimary,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Text(
                    text = "Belum Ada Aplikasi Didekompilasi",
                    style = MaterialTheme.typography.titleMedium,
                    color = JaDecColors.TextPrimary,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Pilih aplikasi terpasang atau file APK dari penyimpanan (hingga 200 MB) untuk mulai inspeksi kode Java, Smali, XML, maupun Flutter.",
                    style = MaterialTheme.typography.bodySmall,
                    color = JaDecColors.TextSecondary,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onOpenAppPickerClick,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("empty_pick_app_button"),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JaDecColors.CyanPrimary,
                            contentColor = JaDecColors.OnCyan
                        )
                    ) {
                        Icon(Icons.Outlined.Android, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Aplikasi", fontWeight = FontWeight.SemiBold)
                    }
                    OutlinedButton(
                        onClick = onPickApkClick,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("empty_pick_apk_button"),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, JaDecColors.EmeraldSecondary.copy(alpha = 0.6f))
                    ) {
                        Icon(
                            Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            tint = JaDecColors.EmeraldSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("File APK", color = JaDecColors.EmeraldSecondary)
                    }
                }
            }
        }
    } else {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 88.dp)
        ) {
            item {
                Text(
                    text = "RIWAYAT DEKOMPILASI",
                    style = MaterialTheme.typography.labelSmall,
                    color = JaDecColors.TextMuted,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                )
            }
            items(recentProjects, key = { it.id }) { project ->
                RecentProjectRow(
                    project = project,
                    onOpen = { onOpenProject(project) },
                    onDelete = { onDeleteProject(project) }
                )
            }
        }
    }
}

@Composable
private fun RecentProjectRow(
    project: ApkProjectEntity,
    onOpen: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        color = JaDecColors.SlateDeepBg,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .testTag("project_card_${project.id}")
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
                    packageName = project.packageName,
                    contentDescription = project.displayName,
                    apkPath = project.apkPath,
                    fallbackToFolderIcon = !project.isInstalledSource
                )

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = project.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            color = JaDecColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (project.isFlutterApp) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = JaDecColors.CyanContainer
                            ) {
                                Text(
                                    text = "FLUTTER",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JaDecColors.CyanPrimary,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = project.packageName,
                        fontFamily = JetBrainsMonoFontFamily,
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            append(formatByteSize(project.apkSizeBytes))
                            append(" • ${project.dexCount} DEX")
                            if (project.isFlutterApp) {
                                append(" • ${project.flutterDartLibsCount} Dart")
                            } else {
                                append(" • ${project.totalClasses} kelas")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = JaDecColors.EmeraldSecondary
                    )
                    if (project.exportedZipName.isNotBlank()) {
                        Text(
                            text = "ZIP: ${project.exportedZipLocation} (${formatByteSize(project.exportedZipSizeBytes)})",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = JaDecColors.CyanPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                IconButton(
                    onClick = onDelete,
                    modifier = Modifier.testTag("delete_project_${project.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Hapus proyek",
                        tint = JaDecColors.TextMuted
                    )
                }
                Icon(
                    imageVector = Icons.Outlined.ChevronRight,
                    contentDescription = "Buka",
                    tint = JaDecColors.CyanPrimary
                )
            }
            HorizontalDivider(
                color = JaDecColors.SlateBorder.copy(alpha = 0.5f),
                modifier = Modifier.padding(start = 72.dp)
            )
        }
    }
}
