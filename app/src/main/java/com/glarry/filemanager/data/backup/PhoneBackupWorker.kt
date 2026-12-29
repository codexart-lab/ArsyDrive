package com.glarry.filemanager.data.backup

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.glarry.filemanager.GlarryApp
import com.glarry.filemanager.MainActivity
import com.glarry.filemanager.R
import com.glarry.filemanager.core.common.Formatters
import com.glarry.filemanager.data.local.db.AppDatabase
import com.glarry.filemanager.data.local.db.DriveIndexEntity
import com.glarry.filemanager.data.local.db.DriveSyncStateEntity
import com.google.api.client.http.HttpResponseException
import com.google.api.services.drive.model.File as DriveFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Streams accessible phone files to Google Drive without staging copies on disk.
 * In smart organized mode (default), sorts Images, Screenshots, Videos, Music, PDFs,
 * Docs, Apps, and Archives directly into `Backup Data/<Category>/`, updates the local
 * Drive index immediately as every folder/file lands (visible live even at 1-3%), and
 * auto-resumes via WorkManager + local verified receipts whenever internet drops.
 */
class PhoneBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val KEY_JOB = "backupJob"
        private const val CHANNEL = "phone_backup"
        private const val NOTIFICATION = 7412
        private const val DONE_NOTIFICATION = 7415
        private const val MAX_SCAN_FILES = 50_000
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    }

    private data class Node(
        val key: String,
        val name: String,
        val mime: String,
        val size: Long,
        val relativePath: String = "",
        val file: File? = null,
        val uri: Uri? = null,
        val modifiedAt: Long = 0
    ) {
        val directory get() = mime == Document.MIME_TYPE_DIR
    }

    private data class ScanResult(val files: Int, val bytes: Long, val complete: Boolean)

    private data class ProgressSnapshot(
        val percent: Int,
        val doneBytes: Long,
        val totalBytes: Long,
        val indeterminate: Boolean
    )

    private class RetryBackup(cause: Throwable) : Exception(cause)
    private class StopBackup(message: String) : Exception(message)

    private var verified = 0
    private var failed = 0
    private var excluded = 0
    private var totalFiles = 0
    private var totalBytes = 0L
    private var doneFiles = 0
    private var accountedBytes = 0L
    private var hasExactTotals = false
    private var lastNotifyAt = 0L
    private var lastSyncStateAt = 0L
    private val issues = mutableListOf<String>()
    private val visited = mutableSetOf<String>()
    private val categoryFolders = mutableMapOf<BackupCategory, String>()

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foreground("ArsyDrive phone backup", "Preparing backup…", 0, indeterminate = true)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString(KEY_JOB)
            ?: return@withContext Result.failure(workDataOf("message" to "Backup settings are missing"))
        val config = PhoneBackupManager(applicationContext).config(id)
            ?: return@withContext Result.failure(workDataOf("message" to "Backup settings are missing"))
        val app = applicationContext as GlarryApp
        val provider = app.container.repository.driveProvider
        val db = AppDatabase.getInstance(applicationContext)
        val indexDao = db.driveIndexDao()
        val syncStateDao = db.driveSyncStateDao()
        val accountDao = db.driveAccountDao()
        val receipts = BackupReceipts(applicationContext)

        suspend fun touchSyncState(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (!force && now - lastSyncStateAt < 1500L) return
            lastSyncStateAt = now
            runCatching {
                val count = indexDao.observeCount(config.email).first()
                val prev = syncStateDao.get(config.email)
                syncStateDao.upsert(
                    DriveSyncStateEntity(
                        accountId = config.email,
                        lastSyncedAt = now,
                        changesToken = prev?.changesToken,
                        indexedCount = count,
                        lastError = null
                    )
                )
                accountDao.updateLastSynced(config.email, now)
            }
        }

        suspend fun recordFolderInIndex(folderId: String, parentId: String, name: String) {
            val now = System.currentTimeMillis()
            runCatching {
                indexDao.upsertAll(
                    listOf(
                        DriveIndexEntity(
                            accountId = config.email,
                            fileId = folderId,
                            parentId = parentId,
                            name = name,
                            mimeType = FOLDER_MIME,
                            extension = "",
                            size = 0L,
                            modifiedAt = now,
                            createdAt = now,
                            isFolder = true,
                            isTrashed = false,
                            syncedAt = now
                        )
                    )
                )
            }
            touchSyncState(force = true)
        }

        suspend fun recordFileInIndex(
            remote: DriveFile,
            parentId: String,
            fallbackName: String,
            fallbackMime: String,
            fallbackSize: Long,
            fallbackModifiedAt: Long,
            forceSyncState: Boolean
        ) {
            val fileId = remote.id ?: return
            val now = System.currentTimeMillis()
            val resolvedName = remote.name ?: fallbackName
            val ext = resolvedName.substringAfterLast('.', "").lowercase()
            runCatching {
                indexDao.upsertAll(
                    listOf(
                        DriveIndexEntity(
                            accountId = config.email,
                            fileId = fileId,
                            parentId = parentId,
                            name = resolvedName,
                            mimeType = remote.mimeType ?: fallbackMime,
                            extension = ext,
                            size = remote.getSize() ?: fallbackSize,
                            modifiedAt = remote.modifiedTime?.value
                                ?: if (fallbackModifiedAt > 0L) fallbackModifiedAt else now,
                            createdAt = remote.createdTime?.value ?: now,
                            thumbnailLink = remote.thumbnailLink,
                            isFolder = false,
                            isTrashed = false,
                            isStarred = remote.starred == true,
                            isShared = remote.shared == true,
                            webViewLink = remote.webViewLink,
                            syncedAt = now
                        )
                    )
                )
            }
            touchSyncState(force = forceSyncState)
        }

        suspend fun ensureReceiptIndexed(receipt: BackupReceipt, parentId: String, fallbackMime: String, modifiedAt: Long) {
            runCatching {
                if (indexDao.get(config.email, receipt.remoteId) == null) {
                    val now = System.currentTimeMillis()
                    indexDao.upsertAll(
                        listOf(
                            DriveIndexEntity(
                                accountId = config.email,
                                fileId = receipt.remoteId,
                                parentId = parentId,
                                name = receipt.name,
                                mimeType = fallbackMime,
                                extension = receipt.name.substringAfterLast('.', "").lowercase(),
                                size = receipt.size,
                                modifiedAt = if (modifiedAt > 0L) modifiedAt else now,
                                createdAt = now,
                                isFolder = false,
                                isTrashed = false,
                                syncedAt = now
                            )
                        )
                    )
                    touchSyncState(force = verified == 1)
                }
            }
        }

        try {
            setForeground(foreground("ArsyDrive phone backup", "Scanning files…", 0, indeterminate = true))
            val root = if (config.entireSharedStorage) {
                if (!PhoneBackupManager(applicationContext).canBackUpEntireStorage()) {
                    throw StopBackup("Shared storage access is unavailable")
                }
                fileNode(Environment.getExternalStorageDirectory(), relativePath = "")
            } else {
                val tree = Uri.parse(config.treeUri ?: throw StopBackup("Select the source folder again"))
                val docId = DocumentsContract.getTreeDocumentId(tree)
                Node(
                    key = "doc:$docId",
                    name = "Selected folder",
                    mime = Document.MIME_TYPE_DIR,
                    size = 0L,
                    relativePath = "",
                    uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
                )
            }

            val scan = estimateTotals(root, config)
            totalFiles = scan.files
            totalBytes = scan.bytes
            hasExactTotals = scan.complete
            if (hasExactTotals) {
                notifyProgress(root.name, 0L, 0L, force = true)
                setProgress(
                    workDataOf(
                        "verified" to 0,
                        "failed" to 0,
                        "excluded" to 0,
                        "percent" to 0,
                        "remaining" to 100,
                        "totalFiles" to totalFiles,
                        "doneFiles" to 0,
                        "bytes" to 0L,
                        "total" to totalBytes
                    )
                )
            }

            val rootFolderName = config.newFolderName
                ?: if (config.organized) BackupRules.DEFAULT_BACKUP_FOLDER else null
            val destination = if (rootFolderName != null) {
                val folderId = driveCall {
                    provider.ensureBackupFolder(
                        config.email,
                        config.parentId,
                        rootFolderName,
                        operationId(id, "destination")
                    )
                }
                recordFolderInIndex(folderId, config.parentId, rootFolderName)
                folderId
            } else config.parentId

            suspend fun categoryFolder(category: BackupCategory): String {
                categoryFolders[category]?.let { return it }
                val folderId = driveCall {
                    provider.ensureBackupFolder(
                        config.email,
                        destination,
                        category.folderName,
                        operationId(id, "category:${category.name}")
                    )
                }
                categoryFolders[category] = folderId
                recordFolderInIndex(folderId, destination, category.folderName)
                return folderId
            }

            suspend fun backupFile(child: Node, targetParent: String) {
                val baseSize = child.size.coerceAtLeast(0L)
                val op = operationId(id, child.key)
                val mime = child.mime.takeUnless {
                    it.isBlank() || it.startsWith("application/vnd.google-apps.")
                } ?: "application/octet-stream"

                // Fast resume path: skip already-verified files instantly without hitting Drive.
                val existingReceipt = receipts.find(op)
                if (existingReceipt != null &&
                    existingReceipt.email == config.email &&
                    (child.size < 0L || existingReceipt.size == child.size)
                ) {
                    verified++
                    doneFiles++
                    accountedBytes += baseSize
                    ensureReceiptIndexed(existingReceipt, targetParent, mime, child.modifiedAt)
                    val snap = computeOverall(0L, 0L, 0L)
                    setProgress(
                        workDataOf(
                            "verified" to verified,
                            "failed" to failed,
                            "excluded" to excluded,
                            "current" to child.name.take(120),
                            "bytes" to snap.doneBytes,
                            "total" to snap.totalBytes,
                            "percent" to snap.percent,
                            "remaining" to (100 - snap.percent),
                            "doneFiles" to doneFiles,
                            "totalFiles" to totalFiles
                        )
                    )
                    notifyProgress(child.name, 0L, 0L, force = hasExactTotals && doneFiles >= totalFiles)
                    return
                }

                val digest = checksum(child)
                val previous = driveCall { provider.findUploadByOperationId(config.email, op) }
                val matching = previous ?: driveCall {
                    provider.findMatchingBackupFile(config.email, targetParent, child.name, digest)
                }
                val remote = matching ?: run {
                    open(child).use { input ->
                        var lastUpdate = 0L
                        driveCall {
                            provider.uploadWithProgress(
                                config.email,
                                input,
                                child.name,
                                mime,
                                targetParent,
                                op,
                                baseSize,
                                child.modifiedAt
                            ) { bytes, total ->
                                if (isStopped) throw IOException("Backup stopped")
                                val now = System.currentTimeMillis()
                                if (now - lastUpdate >= 450L || (total > 0 && bytes >= total)) {
                                    lastUpdate = now
                                    val effectiveFileTotal = if (total > 0L) total else baseSize
                                    val snap = computeOverall(bytes, effectiveFileTotal, baseSize)
                                    runBlocking {
                                        setProgress(
                                            workDataOf(
                                                "verified" to verified,
                                                "failed" to failed,
                                                "current" to child.name.take(120),
                                                "bytes" to snap.doneBytes,
                                                "total" to snap.totalBytes,
                                                "percent" to snap.percent,
                                                "remaining" to (100 - snap.percent),
                                                "doneFiles" to doneFiles,
                                                "totalFiles" to totalFiles
                                            )
                                        )
                                    }
                                    notifyProgress(child.name, bytes, effectiveFileTotal, baseSize = baseSize)
                                }
                            }
                        }
                    }
                }
                if (remote.id.isNullOrBlank() ||
                    !BackupRules.matchesCopy(digest, child.size, remote.md5Checksum, remote.getSize()) ||
                    (targetParent != "root" && remote.parents?.contains(targetParent) != true)
                ) {
                    throw IllegalStateException("Drive checksum or size did not match")
                }
                receipts.save(
                    BackupReceipt(
                        id = op,
                        job = id,
                        email = config.email,
                        name = child.name,
                        source = child.file?.absolutePath ?: requireNotNull(child.uri).toString(),
                        isUri = child.uri != null,
                        remoteId = remote.id,
                        md5 = digest,
                        size = requireNotNull(remote.getSize())
                    )
                )
                verified++
                doneFiles++
                accountedBytes += baseSize
                recordFileInIndex(
                    remote = remote,
                    parentId = targetParent,
                    fallbackName = child.name,
                    fallbackMime = mime,
                    fallbackSize = baseSize,
                    fallbackModifiedAt = child.modifiedAt,
                    forceSyncState = verified == 1 || (hasExactTotals && doneFiles >= totalFiles)
                )
                val snap = computeOverall(0L, 0L, 0L)
                setProgress(
                    workDataOf(
                        "verified" to verified,
                        "failed" to failed,
                        "excluded" to excluded,
                        "current" to child.name.take(120),
                        "bytes" to snap.doneBytes,
                        "total" to snap.totalBytes,
                        "percent" to snap.percent,
                        "remaining" to (100 - snap.percent),
                        "doneFiles" to doneFiles,
                        "totalFiles" to totalFiles
                    )
                )
                notifyProgress(child.name, 0L, 0L, force = hasExactTotals && doneFiles >= totalFiles)
            }

            suspend fun visitDirectory(node: Node, parent: String, depth: Int) {
                currentCoroutineContext().ensureActive()
                if (depth > 128 || !visited.add(node.key)) {
                    record(node.name, "Folder depth or repeated folder")
                    return
                }
                val children = try {
                    children(node, config, countExcluded = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    record(node.name, "Folder unavailable or permission denied")
                    return
                }
                for (child in children) {
                    currentCoroutineContext().ensureActive()
                    val baseSize = child.size.coerceAtLeast(0L)
                    var targetCategory: BackupCategory? = null
                    try {
                        if (child.directory) {
                            val nextParent = if (config.organized) {
                                parent
                            } else {
                                val folderId = driveCall {
                                    provider.ensureBackupFolder(
                                        config.email,
                                        parent,
                                        child.name,
                                        operationId(id, child.key)
                                    )
                                }
                                recordFolderInIndex(folderId, parent, child.name)
                                folderId
                            }
                            visitDirectory(child, nextParent, depth + 1)
                        } else {
                            val targetParent = if (config.organized) {
                                targetCategory = BackupRules.classify(
                                    name = child.name,
                                    mimeType = child.mime,
                                    relativePath = child.relativePath,
                                    includeArchives = config.includeArchives
                                )
                                if (targetCategory == null) continue
                                categoryFolder(targetCategory)
                            } else {
                                parent
                            }
                            backupFile(child, targetParent)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RetryBackup) {
                        throw e
                    } catch (e: StopBackup) {
                        throw e
                    } catch (e: Exception) {
                        record(
                            child.name,
                            when (e) {
                                is SecurityException -> "Permission denied"
                                else -> e.message?.take(100) ?: "Could not back up file"
                            }
                        )
                        if (!child.directory && (!config.organized || targetCategory != null)) {
                            doneFiles++
                            accountedBytes += baseSize
                            notifyProgress(child.name, 0L, 0L)
                        }
                    }
                }
            }

            visitDirectory(root, destination, 0)
            touchSyncState(force = true)
            // Keep Google Changes API token consistent after backup completes.
            runCatching { app.container.driveSyncManager.enqueue(config.email) }

            postDoneNotification(
                title = if (failed == 0) "Backup complete • 100%" else "Backup finished",
                text = if (failed == 0) {
                    "${Formatters.formatProgressSummary(100)} • $verified file(s) in ${rootFolderName ?: "Drive"}"
                } else {
                    "$verified file(s) backed up • $failed failed"
                },
                subText = if (failed == 0) "0% left" else null
            )
            Result.success(
                workDataOf(
                    "verified" to verified,
                    "failed" to failed,
                    "excluded" to excluded,
                    "percent" to if (failed == 0) 100 else computeOverall(0L, 0L, 0L).percent,
                    "remaining" to if (failed == 0) 0 else (100 - computeOverall(0L, 0L, 0L).percent),
                    "doneFiles" to doneFiles,
                    "totalFiles" to totalFiles,
                    "message" to issues.joinToString("\n").take(1500)
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: RetryBackup) {
            // Never give up on transient internet drops — keep receipts and auto-resume when online.
            val snap = computeOverall(0L, 0L, 0L)
            val remaining = 100 - snap.percent
            postPausedNotification(snap.percent, remaining)
            setProgress(
                workDataOf(
                    "verified" to verified,
                    "failed" to failed,
                    "excluded" to excluded,
                    "current" to "Waiting for internet to resume…",
                    "bytes" to snap.doneBytes,
                    "total" to snap.totalBytes,
                    "percent" to snap.percent,
                    "remaining" to remaining,
                    "doneFiles" to doneFiles,
                    "totalFiles" to totalFiles
                )
            )
            Result.retry()
        } catch (e: Exception) {
            val msg = (e.message ?: "Backup failed").take(500)
            postDoneNotification("Mobile backup paused", msg)
            Result.failure(
                workDataOf(
                    "message" to msg,
                    "verified" to verified,
                    "failed" to failed
                )
            )
        }
    }

    private fun record(name: String, reason: String) {
        failed++
        if (issues.size < 12) issues.add("${name.take(60)}: ${reason.take(100)}")
    }

    private suspend fun <T> driveCall(call: suspend () -> kotlin.Result<T>): T {
        return try {
            call().getOrThrow()
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpResponseException) {
            when (e.statusCode) {
                429, in 500..599 -> throw RetryBackup(e)
                401 -> throw StopBackup("Google Drive session expired. Reconnect your account to resume.")
                403 -> {
                    val details = "${e.message.orEmpty()} ${e.content.orEmpty()}".lowercase()
                    if (details.contains("quota")) {
                        throw StopBackup("Google Drive storage is full. Free up space in Drive and retry.")
                    }
                    throw StopBackup("Drive access was denied. Check the account and tap Resume.")
                }
                else -> throw e
            }
        } catch (e: IOException) {
            throw RetryBackup(e)
        }
    }

    private fun fileNode(file: File, relativePath: String): Node = Node(
        key = "file:" + file.absolutePath,
        name = file.name.ifBlank { "Internal storage" },
        mime = if (file.isDirectory) Document.MIME_TYPE_DIR else
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
                ?: "application/octet-stream",
        size = if (file.isDirectory) 0L else file.length(),
        relativePath = relativePath,
        file = file,
        modifiedAt = file.lastModified()
    )

    private fun children(node: Node, config: PhoneBackupConfig, countExcluded: Boolean): List<Node> {
        node.file?.let { dir ->
            val root = Environment.getExternalStorageDirectory().absolutePath
            return (dir.listFiles() ?: throw IOException("Cannot read folder")).mapNotNull { file ->
                val relative = file.absolutePath.removePrefix(root).replace('\\', '/').trimStart('/')
                val skip = Files.isSymbolicLink(file.toPath()) ||
                    (config.organized && BackupRules.shouldSkipPath(relative)) ||
                    (config.entireSharedStorage && (
                        relative.equals("Android/data", ignoreCase = true) ||
                            relative.equals("Android/obb", ignoreCase = true)
                        ))
                if (skip) {
                    if (countExcluded) excluded++
                    null
                } else {
                    fileNode(file, relativePath = relative)
                }
            }
        }
        val tree = Uri.parse(config.treeUri ?: throw IOException("Missing folder grant"))
        val docId = DocumentsContract.getDocumentId(node.uri ?: throw IOException("Missing document"))
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED
        )
        val cursor = applicationContext.contentResolver.query(childrenUri, columns, null, null, null)
            ?: throw IOException("Document provider unavailable")
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    val id = it.getString(0) ?: throw IOException("Missing document ID")
                    val name = it.getString(1) ?: throw IOException("Missing document name")
                    val mime = it.getString(2) ?: "application/octet-stream"
                    val size = if (it.isNull(3)) -1L else it.getLong(3)
                    val modified = if (it.isNull(4)) 0L else it.getLong(4)
                    val rel = if (node.relativePath.isBlank()) name else "${node.relativePath}/$name"
                    if (config.organized && BackupRules.shouldSkipPath(rel)) {
                        if (countExcluded) excluded++
                        continue
                    }
                    add(
                        Node(
                            key = "doc:$id",
                            name = name,
                            mime = mime,
                            size = size,
                            relativePath = rel,
                            uri = DocumentsContract.buildDocumentUriUsingTree(tree, id),
                            modifiedAt = modified
                        )
                    )
                }
            }
        }
    }

    private fun open(node: Node): InputStream = node.file?.inputStream()
        ?: node.uri?.let { applicationContext.contentResolver.openInputStream(it) }
        ?: throw IOException("Cannot open source")

    private suspend fun checksum(node: Node): String {
        val digest = MessageDigest.getInstance("MD5")
        open(node).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun operationId(job: String, key: String): String = BackupRules.operationId(job, key)

    private suspend fun estimateTotals(root: Node, config: PhoneBackupConfig): ScanResult {
        val maxScanMs = if (config.entireSharedStorage) 20_000L else 12_000L
        val deadline = System.currentTimeMillis() + maxScanMs
        val scanVisited = mutableSetOf<String>()
        var files = 0
        var bytes = 0L
        var complete = true

        suspend fun scan(node: Node, depth: Int) {
            if (!complete) return
            currentCoroutineContext().ensureActive()
            if (depth > 128 || !scanVisited.add(node.key)) return
            if (System.currentTimeMillis() >= deadline || files >= MAX_SCAN_FILES) {
                complete = false
                return
            }
            val list = try {
                children(node, config, countExcluded = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return
            }
            for (child in list) {
                currentCoroutineContext().ensureActive()
                if (System.currentTimeMillis() >= deadline || files >= MAX_SCAN_FILES) {
                    complete = false
                    return
                }
                if (child.directory) {
                    scan(child, depth + 1)
                } else {
                    if (config.organized &&
                        BackupRules.classify(
                            name = child.name,
                            mimeType = child.mime,
                            relativePath = child.relativePath,
                            includeArchives = config.includeArchives
                        ) == null
                    ) continue
                    files++
                    if (child.size > 0L) bytes += child.size
                }
            }
        }
        scan(root, 0)
        return ScanResult(files, bytes, complete)
    }

    private fun computeOverall(currentBytes: Long, currentTotal: Long, baseSize: Long): ProgressSnapshot {
        return when {
            hasExactTotals && totalBytes > 0L -> {
                val inFlight = if (baseSize > 0L) currentBytes.coerceIn(0L, baseSize) else 0L
                val done = (accountedBytes + inFlight).coerceIn(0L, totalBytes)
                ProgressSnapshot(Formatters.progressPercent(done, totalBytes), done, totalBytes, indeterminate = false)
            }
            hasExactTotals && totalFiles > 0 -> {
                val pct = Formatters.progressPercent(doneFiles.toLong(), totalFiles.toLong())
                ProgressSnapshot(pct, currentBytes, currentTotal, indeterminate = false)
            }
            currentTotal > 0L -> {
                val pct = Formatters.progressPercent(currentBytes, currentTotal)
                ProgressSnapshot(pct, currentBytes, currentTotal, indeterminate = false)
            }
            else -> ProgressSnapshot(0, currentBytes, currentTotal, indeterminate = true)
        }
    }

    private fun notifyProgress(
        currentName: String,
        currentBytes: Long,
        currentTotal: Long,
        baseSize: Long = currentTotal,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifyAt < 400L) return
        lastNotifyAt = now
        val snap = computeOverall(currentBytes, currentTotal, baseSize)
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val note = if (snap.indeterminate) {
            val detail = if (currentBytes > 0L) {
                "${Formatters.formatFileSize(currentBytes)} uploaded • $verified backed up"
            } else {
                "$verified file(s) backed up"
            }
            foreground("Backing up mobile", detail, 0, indeterminate = true, bigText = "$detail\n$currentName").notification
        } else {
            val remaining = 100 - snap.percent
            val countPart = if (hasExactTotals && totalFiles > 0) " • $doneFiles/$totalFiles files" else ""
            val sizePart = if (snap.totalBytes > 0L) {
                " (${Formatters.formatFileSize(snap.doneBytes)} / ${Formatters.formatFileSize(snap.totalBytes)})"
            } else ""
            val summary = "${snap.percent}% done • $remaining% left$countPart"
            val big = "$summary$sizePart\n$currentName"
            val title = if (hasExactTotals) {
                "Backing up mobile • ${snap.percent}%"
            } else {
                "Backing up $currentName • ${snap.percent}%"
            }
            foreground(
                title = title,
                text = summary,
                percent = snap.percent,
                indeterminate = false,
                subText = "$remaining% left",
                bigText = big
            ).notification
        }
        try {
            manager.notify(NOTIFICATION, note)
        } catch (_: SecurityException) { }
    }

    private fun postPausedNotification(percent: Int, remaining: Int) {
        ensureChannel()
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val note = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (hasExactTotals) "Backup paused • $percent%" else "Backup paused")
            .setContentText(
                if (hasExactTotals) "$percent% done • $remaining% left • Waiting for internet"
                else "Waiting for internet to resume automatically"
            )
            .apply { if (hasExactTotals) setSubText("$remaining% left") }
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setProgress(100, percent.coerceIn(0, 100), !hasExactTotals)
            .setContentIntent(intent)
            .build()
        try {
            manager.notify(DONE_NOTIFICATION, note)
        } catch (_: SecurityException) { }
    }

    private fun ensureChannel() {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Phone backup", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun foreground(
        title: String,
        text: String,
        percent: Int,
        indeterminate: Boolean,
        subText: String? = null,
        bigText: String? = null
    ): ForegroundInfo {
        ensureChannel()
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .apply {
                if (!subText.isNullOrBlank()) setSubText(subText)
                if (!bigText.isNullOrBlank()) setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(intent)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                NOTIFICATION,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION, notification)
        }
    }

    private fun postDoneNotification(title: String, text: String, subText: String? = null) {
        ensureChannel()
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val note = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .apply { if (!subText.isNullOrBlank()) setSubText(subText) }
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .setContentIntent(intent)
            .build()
        try {
            manager.notify(DONE_NOTIFICATION, note)
        } catch (_: SecurityException) { }
    }
}
