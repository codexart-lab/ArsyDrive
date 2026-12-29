package com.glarry.filemanager.feature.projects

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.CopyAll
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.glarry.filemanager.core.common.FileActions
import com.glarry.filemanager.core.common.Formatters
import com.glarry.filemanager.core.common.PathFormatters
import com.glarry.filemanager.core.design.AccentBlue
import com.glarry.filemanager.core.design.AccentBlueSoft
import com.glarry.filemanager.core.design.CodeCyan
import com.glarry.filemanager.core.design.ConfirmDeleteDialog
import com.glarry.filemanager.core.design.glarryCheckboxColors
import com.glarry.filemanager.core.design.glarryDangerButtonColors
import com.glarry.filemanager.core.design.DangerRed
import com.glarry.filemanager.core.design.EmptyStateView
import com.glarry.filemanager.core.design.PureWhite
import com.glarry.filemanager.core.design.SurfaceVariant
import com.glarry.filemanager.core.design.TextPrimary
import com.glarry.filemanager.core.design.TextSecondary
import com.glarry.filemanager.core.design.TextTertiary
import com.glarry.filemanager.domain.usecase.DuplicateScanPhase
import com.glarry.filemanager.feature.preview.CodeViewerScreen
import androidx.compose.ui.platform.LocalContext
import java.io.File

@Composable
fun ProjectsScreen(
    viewModel: ProjectsViewModel,
    onOpenProjectFolder: (File) -> Unit
) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var confirmTrashDuplicates by remember { mutableStateOf(false) }
    val tabs = listOf("Projects", "Duplicates")

    LaunchedEffect(Unit) {
        viewModel.loadProjectsIfNeeded()
    }
    LaunchedEffect(state.statusMessage) {
        state.statusMessage?.let {
            snackbar.showSnackbar(it)
            viewModel.clearStatusMessage()
        }
    }

    state.activeCodeFile?.let { file ->
        CodeViewerScreen(
            pathOrUri = file.absolutePath,
            displayName = file.name,
            onClose = { viewModel.closeCodeViewer() }
        )
        return
    }

    BackHandler(enabled = state.selectedDuplicatePaths.isNotEmpty() && state.selectedTab == 1) {
        viewModel.clearDuplicateSelection()
    }

    Scaffold(
        topBar = {
            Surface(modifier = Modifier.fillMaxWidth(), color = PureWhite) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Code & Tools",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = {
                            if (state.selectedTab == 0) viewModel.loadProjects()
                            else if (!state.isScanningDuplicates) viewModel.scanDuplicates()
                        }) {
                            Icon(Icons.Rounded.Refresh, "Rescan", tint = TextPrimary)
                        }
                    }

                    TabRow(
                        selectedTabIndex = state.selectedTab,
                        containerColor = PureWhite,
                        contentColor = AccentBlue,
                        indicator = { tabPositions ->
                            TabRowDefaults.SecondaryIndicator(
                                Modifier.tabIndicatorOffset(tabPositions[state.selectedTab]),
                                color = AccentBlue,
                                height = 3.dp
                            )
                        }
                    ) {
                        tabs.forEachIndexed { index, title ->
                            val selected = state.selectedTab == index
                            Tab(
                                selected = selected,
                                onClick = { viewModel.setTab(index) },
                                text = {
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) AccentBlue else TextSecondary
                                    )
                                }
                            )
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (state.selectedTab == 1 && state.selectedDuplicatePaths.isNotEmpty()) {
                Surface(modifier = Modifier.fillMaxWidth(), color = PureWhite, shadowElevation = 8.dp) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "${state.selectedDuplicatePaths.size} selected",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "Free ${Formatters.formatFileSize(state.selectedBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                        TextButton(onClick = { viewModel.clearDuplicateSelection() }) {
                            Text("Clear")
                        }
                        Spacer(Modifier.width(6.dp))
                        Button(
                            onClick = { confirmTrashDuplicates = true },
                            colors = glarryDangerButtonColors(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Delete, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Trash")
                        }
                    }
                }
            }
        },
        containerColor = PureWhite
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(PureWhite)
                .padding(padding)
        ) {
            if (state.selectedTab == 0) {
                when {
                    state.isLoadingProjects -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = AccentBlue)
                            Spacer(Modifier.height(12.dp))
                            Text("Scanning for projects…", color = TextSecondary)
                        }
                    }
                    state.projects.isEmpty() -> EmptyStateView(
                        icon = Icons.Rounded.Code,
                        title = "No code projects detected",
                        message = "ArsyDrive automatically finds Android, Node.js, Python, Rust, and Go project roots.",
                        actionLabel = "Scan Storage",
                        onActionClick = { viewModel.loadProjects() }
                    )
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(state.projects, key = { it.path }, contentType = { "project" }) { proj ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onOpenProjectFolder(File(proj.path)) },
                                colors = CardDefaults.cardColors(containerColor = SurfaceVariant),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(CodeCyan.copy(alpha = 0.15f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Code,
                                            contentDescription = null,
                                            tint = CodeCyan,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(14.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = proj.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = proj.type,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AccentBlue,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = "${proj.fileCount} entries • ${Formatters.formatDate(proj.lastModified)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextSecondary
                                        )
                                    }
                                    Icon(Icons.Rounded.FolderOpen, null, tint = TextTertiary, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
            } else {
                when {
                    state.isScanningDuplicates -> Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator(color = AccentBlue)
                        val progress = state.scanProgress
                        if (progress != null) {
                            Spacer(Modifier.height(18.dp))
                            Text(
                                if (progress.phase == DuplicateScanPhase.COLLECTING) {
                                    "Finding files… ${progress.done}"
                                } else {
                                    "Comparing ${progress.done} of ${progress.total}"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            val fraction = progress.fraction
                            if (fraction != null) {
                                Spacer(Modifier.height(10.dp))
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier.fillMaxWidth(0.75f),
                                    color = AccentBlue
                                )
                            }
                            progress.currentName?.let { name ->
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            TextButton(onClick = { viewModel.cancelDuplicateScan() }) {
                                Text("Cancel scan", color = DangerRed)
                            }
                        }
                    }
                    state.duplicates.isEmpty() -> EmptyStateView(
                        icon = Icons.Rounded.CopyAll,
                        title = if (state.hasScannedDuplicates) "Storage is clean" else "Find duplicate files",
                        message = if (state.hasScannedDuplicates) {
                            "No duplicate files found across your storage."
                        } else {
                            "Compares exact file size and streaming SHA-256 hash so you can safely free up space."
                        },
                        actionLabel = if (state.hasScannedDuplicates) "Scan Again" else "Scan Now",
                        onActionClick = { viewModel.scanDuplicates() }
                    )
                    else -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item(key = "summary", contentType = { "summary" }) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                color = AccentBlueSoft
                            ) {
                                Row(
                                    Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "${state.duplicates.size} duplicate groups",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = TextPrimary
                                        )
                                        Text(
                                            "Up to ${Formatters.formatFileSize(state.reclaimableBytes)} reclaimable",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextSecondary
                                        )
                                    }
                                    OutlinedButton(
                                        onClick = { viewModel.autoSelectDuplicatesKeepNewest() },
                                        shape = RoundedCornerShape(12.dp),
                                        border = androidx.compose.foundation.BorderStroke(1.dp, AccentBlue.copy(alpha = 0.5f)),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentBlue)
                                    ) {
                                        Icon(Icons.Rounded.AutoAwesome, null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Select extra")
                                    }
                                }
                            }
                        }
                        items(state.duplicates, key = { it.hash }, contentType = { "group" }) { group ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                colors = CardDefaults.cardColors(containerColor = SurfaceVariant),
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = "${Formatters.formatFileSize(group.size)} each • ${group.items.size} copies",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = AccentBlue,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Text(
                                            text = group.hash.take(10),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextTertiary
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    group.items.forEach { item ->
                                        val checked = item.path in state.selectedDuplicatePaths
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .clickable { viewModel.toggleDuplicateSelection(item.path) }
                                                .padding(vertical = 4.dp, horizontal = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Checkbox(
                                                checked = checked,
                                                onCheckedChange = null,
                                                colors = glarryCheckboxColors()
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    text = item.name,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    text = remember(item.path) { PathFormatters.compactPath(item.path, maxSegments = 3) },
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = TextSecondary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            IconButton(onClick = {
                                                val f = File(item.path)
                                                if (item.isCodeOrText) viewModel.viewCodeFile(f)
                                                else FileActions.open(context, f)
                                            }) {
                                                Icon(Icons.Rounded.FolderOpen, "Open", tint = TextSecondary, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmTrashDuplicates) {
        ConfirmDeleteDialog(
            itemCount = state.selectedDuplicatePaths.size,
            localTrash = true,
            onDismiss = { confirmTrashDuplicates = false },
            onConfirm = {
                confirmTrashDuplicates = false
                viewModel.trashSelectedDuplicates()
            }
        )
    }
}
