package com.glarry.filemanager.feature.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.FilterNone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.glarry.filemanager.GlarryApp
import com.glarry.filemanager.MainActivity
import com.glarry.filemanager.core.common.Formatters
import com.glarry.filemanager.core.common.PathFormatters
import com.glarry.filemanager.core.design.AccentBlue
import com.glarry.filemanager.core.design.AccentBlueSoft
import com.glarry.filemanager.core.design.BorderSubtle
import com.glarry.filemanager.core.design.DangerRed
import com.glarry.filemanager.core.design.DividerColor
import com.glarry.filemanager.core.design.FileCategoryIcon
import com.glarry.filemanager.core.design.FolderYellow
import com.glarry.filemanager.core.design.GlarryTheme
import com.glarry.filemanager.core.design.OffWhite
import com.glarry.filemanager.core.design.PureWhite
import com.glarry.filemanager.core.design.SurfaceVariant
import com.glarry.filemanager.core.design.TextPrimary
import com.glarry.filemanager.core.design.TextSecondary
import com.glarry.filemanager.core.design.TextTertiary
import com.glarry.filemanager.core.design.glarryPrimaryButtonColors
import com.glarry.filemanager.core.design.glarrySwitchColors
import com.glarry.filemanager.data.drive.DriveAuth
import com.glarry.filemanager.data.transfer.ShareUploadService
import com.glarry.filemanager.domain.model.DriveAccount
import com.glarry.filemanager.domain.model.FileCategory
import com.glarry.filemanager.domain.model.StorageItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.UUID

private data class SharedFileMeta(
    val uri: Uri,
    val name: String,
    val size: Long,
    val mimeType: String,
    val category: FileCategory
)

class ShareUploadActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fromExtra = when (intent?.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
            )
            Intent.ACTION_SEND_MULTIPLE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            }
            else -> emptyList()
        }
        val fromClip = intent?.clipData?.let { clip ->
            (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        }.orEmpty()
        val uris = (fromExtra + fromClip).filter { it.scheme == "content" }.distinct()
        if (uris.isEmpty()) {
            finish()
            return
        }
        setContent {
            GlarryTheme {
                ShareDestinationScreen(uris)
            }
        }
    }

    @Composable
    private fun ShareDestinationScreen(uris: List<Uri>) {
        val context = LocalContext.current
        val repository = remember { (application as GlarryApp).container.repository }
        val accountFlow = remember { repository.getDriveAccounts() }
        val accounts by accountFlow.collectAsState(initial = emptyList())

        var previews by remember { mutableStateOf<List<SharedFileMeta>>(emptyList()) }
        var email by remember { mutableStateOf<String?>(null) }
        var path by remember { mutableStateOf(listOf("root" to "My Drive")) }
        var folders by remember { mutableStateOf<List<StorageItem>>(emptyList()) }
        var loading by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var retryNonce by remember { mutableIntStateOf(0) }
        var showCreateDialog by remember { mutableStateOf(false) }
        var newFolderDraft by remember { mutableStateOf("") }
        var creatingBusy by remember { mutableStateOf(false) }
        var wifiOnly by remember { mutableStateOf(false) }
        var skipIdentical by remember { mutableStateOf(true) }
        val scope = rememberCoroutineScope()

        // Read metadata off the main thread for snappy launch.
        LaunchedEffect(uris) {
            previews = withContext(Dispatchers.IO) {
                uris.mapIndexed { index, uri ->
                    var name = "File ${index + 1}"
                    var size = 0L
                    runCatching {
                        contentResolver.query(
                            uri,
                            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                            null,
                            null,
                            null
                        )?.use { c ->
                            if (c.moveToFirst()) {
                                name = c.getString(0)?.takeIf { it.isNotBlank() } ?: name
                                if (!c.isNull(1)) size = c.getLong(1)
                            }
                        }
                    }
                    val mime = runCatching { contentResolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
                    val ext = name.substringAfterLast('.', "")
                    SharedFileMeta(
                        uri = uri,
                        name = name,
                        size = size.coerceAtLeast(0L),
                        mimeType = mime,
                        category = StorageItem.resolveCategory(mime, ext, false)
                    )
                }
            }
        }

        // Default to active account (or first connected account).
        LaunchedEffect(accounts) {
            if (email == null && accounts.isNotEmpty()) {
                email = accounts.firstOrNull { it.isActive }?.email ?: accounts.first().email
            }
            if (email != null && accounts.none { it.email == email }) {
                email = accounts.firstOrNull()?.email
            }
        }

        // Load Drive folders for the current path.
        LaunchedEffect(email, path, retryNonce) {
            val account = email ?: return@LaunchedEffect
            loading = true
            error = null
            try {
                val result = mutableListOf<StorageItem>()
                var token: String? = null
                do {
                    val page = repository.driveProvider.listFolder(account, path.last().first, token).getOrThrow()
                    result.addAll(page.items.filter { it.isDirectory })
                    token = page.nextPageToken
                } while (token != null)
                folders = result.sortedBy { it.name.lowercase() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                folders = emptyList()
                error = DriveAuth.friendlyMessage(e)
            } finally {
                loading = false
            }
        }

        val totalBytes = remember(previews) { previews.sumOf { it.size } }
        val destinationLabel = remember(path) { PathFormatters.compactTrail(path.map { it.second }, maxChars = 38) }

        Scaffold(
            topBar = {
                Surface(Modifier.fillMaxWidth().statusBarsPadding(), color = PureWhite) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { finish() }) {
                            Icon(Icons.Rounded.Close, "Close", tint = TextPrimary)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Save to Google Drive",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = TextPrimary
                            )
                            Text(
                                buildString {
                                    append("${uris.size} ${if (uris.size == 1) "item" else "items"}")
                                    if (totalBytes > 0L) append(" • ${Formatters.formatFileSize(totalBytes)}")
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = AccentBlueSoft,
                            modifier = Modifier.padding(end = 8.dp).size(38.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.CloudUpload, null, tint = AccentBlue, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            },
            bottomBar = {
                if (accounts.isNotEmpty() && email != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = PureWhite,
                        shadowElevation = 10.dp
                    ) {
                        Column(
                            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(bottom = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Folder, null, tint = FolderYellow, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    destinationLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Button(
                                modifier = Modifier.fillMaxWidth().height(52.dp),
                                shape = RoundedCornerShape(16.dp),
                                colors = glarryPrimaryButtonColors(),
                                enabled = !loading && !creatingBusy,
                                onClick = {
                                    val account = email ?: return@Button
                                    val clip = ClipData.newUri(contentResolver, "Shared files", uris.first())
                                    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
                                    val service = Intent(this@ShareUploadActivity, ShareUploadService::class.java).apply {
                                        clipData = clip
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        putExtra(ShareUploadService.EMAIL, account)
                                        putExtra(ShareUploadService.PARENT, path.last().first)
                                        putExtra(ShareUploadService.SESSION, UUID.randomUUID().toString())
                                        putExtra(ShareUploadService.WIFI_ONLY, wifiOnly)
                                        putExtra(ShareUploadService.SKIP_IDENTICAL, skipIdentical)
                                    }
                                    try {
                                        startForegroundService(service)
                                        finish()
                                    } catch (e: Exception) {
                                        error = "Could not start background upload: ${e.message ?: "try again"}"
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.CloudUpload, null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "Upload ${uris.size} ${if (uris.size == 1) "file" else "files"}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            },
            containerColor = OffWhite
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Shared files preview strip
                if (previews.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeading("Selected files")
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(end = 4.dp)
                        ) {
                            items(previews, key = { it.uri.toString() }) { meta ->
                                SharedPreviewCard(meta, context)
                            }
                        }
                    }
                }

                // Drive account picker
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionHeading("Google Drive account")
                    if (accounts.isEmpty()) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = PureWhite,
                            border = BorderStroke(1.dp, BorderSubtle)
                        ) {
                            Column(
                                Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Box(
                                    Modifier.size(56.dp).clip(CircleShape).background(AccentBlueSoft),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.Cloud, null, tint = AccentBlue, modifier = Modifier.size(28.dp))
                                }
                                Spacer(Modifier.height(12.dp))
                                Text("No Drive account connected", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Connect a Google account in ArsyDrive, then share your files again.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center
                                )
                                Spacer(Modifier.height(16.dp))
                                Button(
                                    onClick = {
                                        startActivity(Intent(this@ShareUploadActivity, MainActivity::class.java))
                                        finish()
                                    },
                                    colors = glarryPrimaryButtonColors(),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Text("Open ArsyDrive")
                                }
                            }
                        }
                    } else {
                        accounts.forEach { account ->
                            AccountChoiceCard(
                                account = account,
                                selected = email == account.email,
                                onClick = {
                                    if (email != account.email) {
                                        email = account.email
                                        path = listOf("root" to "My Drive")
                                    }
                                }
                            )
                        }
                    }
                }

                // Folder Browser
                if (email != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SectionHeading("Save location", Modifier.weight(1f))
                            TextButton(
                                onClick = {
                                    newFolderDraft = ""
                                    showCreateDialog = true
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Rounded.CreateNewFolder, null, tint = AccentBlue, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("New", color = AccentBlue)
                            }
                            TextButton(
                                onClick = {
                                    newFolderDraft = LocalDate.now().toString()
                                    showCreateDialog = true
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(Icons.Rounded.CalendarToday, null, tint = AccentBlue, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Dated", color = AccentBlue)
                            }
                        }

                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = PureWhite,
                            border = BorderStroke(1.dp, BorderSubtle)
                        ) {
                            Column {
                                // Breadcrumbs
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(SurfaceVariant)
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (path.size > 1) {
                                        IconButton(
                                            onClick = { path = path.dropLast(1) },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Up", tint = TextPrimary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    val crumbState = rememberLazyListState()
                                    LaunchedEffect(path.size) {
                                        if (path.isNotEmpty()) crumbState.animateScrollToItem(path.lastIndex)
                                    }
                                    LazyRow(
                                        state = crumbState,
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                        contentPadding = PaddingValues(horizontal = 4.dp)
                                    ) {
                                        itemsIndexed(path) { index, (_, name) ->
                                            val isLast = index == path.lastIndex
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                Text(
                                                    name,
                                                    style = MaterialTheme.typography.labelLarge,
                                                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = if (isLast) TextPrimary else AccentBlue,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier
                                                        .widthIn(max = 150.dp)
                                                        .clip(RoundedCornerShape(8.dp))
                                                        .clickable(enabled = !isLast) { path = path.take(index + 1) }
                                                        .padding(horizontal = 6.dp, vertical = 4.dp)
                                                )
                                                if (!isLast) {
                                                    Icon(Icons.Rounded.ChevronRight, null, tint = TextTertiary, modifier = Modifier.size(16.dp))
                                                }
                                            }
                                        }
                                    }
                                }

                                HorizontalDivider(color = DividerColor)

                                when {
                                    loading -> Box(
                                        Modifier.fillMaxWidth().height(150.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            CircularProgressIndicator(Modifier.size(26.dp), color = AccentBlue, strokeWidth = 2.5.dp)
                                            Spacer(Modifier.height(8.dp))
                                            Text("Loading folders…", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                                        }
                                    }
                                    error != null -> Column(
                                        Modifier.fillMaxWidth().padding(20.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Text(
                                            error.orEmpty(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = DangerRed,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(Modifier.height(8.dp))
                                        TextButton(onClick = { retryNonce++ }) {
                                            Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Retry", color = AccentBlue)
                                        }
                                    }
                                    folders.isEmpty() -> Column(
                                        Modifier.fillMaxWidth().padding(24.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Icon(Icons.Rounded.FolderOpen, null, tint = TextTertiary, modifier = Modifier.size(32.dp))
                                        Spacer(Modifier.height(6.dp))
                                        Text("No subfolders here", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                                        Text(
                                            "Files will be saved right inside ${path.last().second}.",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextTertiary
                                        )
                                    }
                                    else -> LazyColumn(
                                        modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)
                                    ) {
                                        items(folders, key = { it.id }) { folder ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        path = path + (folder.id.removePrefix("drive_") to folder.name)
                                                    }
                                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Box(
                                                    Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)).background(FolderYellow.copy(alpha = 0.14f)),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(Icons.Rounded.Folder, null, tint = FolderYellow, modifier = Modifier.size(20.dp))
                                                }
                                                Spacer(Modifier.width(12.dp))
                                                Text(
                                                    folder.name,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    color = TextPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Icon(Icons.Rounded.ChevronRight, null, tint = TextTertiary, modifier = Modifier.size(20.dp))
                                            }
                                            HorizontalDivider(color = DividerColor, modifier = Modifier.padding(start = 62.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Upload options
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeading("Upload options")
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(18.dp),
                            color = PureWhite,
                            border = BorderStroke(1.dp, BorderSubtle)
                        ) {
                            Column {
                                OptionSwitchRow(
                                    icon = Icons.Rounded.Wifi,
                                    title = "Wi-Fi / unmetered only",
                                    subtitle = "Pause upload until connected to Wi-Fi",
                                    checked = wifiOnly,
                                    onCheckedChange = { wifiOnly = it }
                                )
                                HorizontalDivider(color = DividerColor, modifier = Modifier.padding(horizontal = 16.dp))
                                OptionSwitchRow(
                                    icon = Icons.Rounded.FilterNone,
                                    title = "Skip duplicate files",
                                    subtitle = "Avoid re-uploading identical files in this folder",
                                    checked = skipIdentical,
                                    onCheckedChange = { skipIdentical = it }
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
            }
        }

        if (showCreateDialog) {
            AlertDialog(
                onDismissRequest = { if (!creatingBusy) showCreateDialog = false },
                title = { Text("New folder in ${path.last().second}") },
                text = {
                    OutlinedTextField(
                        value = newFolderDraft,
                        onValueChange = { newFolderDraft = it },
                        label = { Text("Folder name") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentBlue,
                            focusedLabelColor = AccentBlue
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                confirmButton = {
                    Button(
                        enabled = newFolderDraft.isNotBlank() && !creatingBusy,
                        colors = glarryPrimaryButtonColors(),
                        onClick = {
                            val account = email ?: return@Button
                            val name = newFolderDraft.trim()
                            creatingBusy = true
                            scope.launch {
                                repository.driveProvider.createFolder(account, name, path.last().first)
                                    .onSuccess { created ->
                                        path = path + (created.id.removePrefix("drive_") to created.name)
                                        showCreateDialog = false
                                        newFolderDraft = ""
                                    }
                                    .onFailure { e ->
                                        error = DriveAuth.friendlyMessage(e)
                                        showCreateDialog = false
                                    }
                                creatingBusy = false
                            }
                        }
                    ) {
                        Text(if (creatingBusy) "Creating…" else "Create & open")
                    }
                },
                dismissButton = {
                    TextButton(enabled = !creatingBusy, onClick = { showCreateDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
private fun SectionHeading(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = TextSecondary,
        modifier = modifier.padding(start = 4.dp)
    )
}

@Composable
private fun SharedPreviewCard(meta: SharedFileMeta, context: android.content.Context) {
    val isVisual = meta.category == FileCategory.IMAGES || meta.category == FileCategory.VIDEOS
    Surface(
        modifier = Modifier.width(126.dp),
        shape = RoundedCornerShape(16.dp),
        color = PureWhite,
        border = BorderStroke(1.dp, BorderSubtle)
    ) {
        Column(Modifier.padding(8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(82.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(SurfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                if (isVisual) {
                    AsyncImage(
                        model = remember(meta.uri) {
                            ImageRequest.Builder(context)
                                .data(meta.uri)
                                .size(220)
                                .crossfade(false)
                                .build()
                        },
                        contentDescription = meta.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    FileCategoryIcon(
                        category = meta.category,
                        isDirectory = false,
                        modifier = Modifier.size(44.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                meta.name,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                if (meta.size > 0L) Formatters.formatFileSize(meta.size) else meta.category.name.lowercase().replaceFirstChar { it.uppercase() },
                style = MaterialTheme.typography.labelSmall,
                color = TextTertiary,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun AccountChoiceCard(account: DriveAccount, selected: Boolean, onClick: () -> Unit) {
    val progress = if (account.totalStorageBytes > 0L) {
        (account.usedStorageBytes.toFloat() / account.totalStorageBytes.toFloat()).coerceIn(0f, 1f)
    } else 0f
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        color = if (selected) AccentBlueSoft else PureWhite,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) AccentBlue else BorderSubtle)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(42.dp).clip(CircleShape).background(AccentBlue),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    (account.displayName.firstOrNull() ?: account.email.firstOrNull() ?: 'G').uppercase(),
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium
                )
                if (account.photoUrl != null) {
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(account.photoUrl)
                            .size(120)
                            .build(),
                        contentDescription = account.displayName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    account.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    account.email,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (account.totalStorageBytes > 0L) {
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(0.8f).height(4.dp).clip(RoundedCornerShape(2.dp)),
                        color = if (progress > 0.9f) DangerRed else AccentBlue,
                        trackColor = SurfaceVariant,
                        strokeCap = StrokeCap.Round
                    )
                }
            }
            if (selected) {
                Icon(Icons.Rounded.CheckCircle, "Selected", tint = AccentBlue, modifier = Modifier.size(24.dp))
            } else {
                Box(
                    Modifier
                        .size(22.dp)
                        .border(2.dp, TextTertiary, CircleShape)
                )
            }
        }
    }
}

@Composable
private fun OptionSwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = AccentBlue, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, color = TextPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = glarrySwitchColors()
        )
    }
}
