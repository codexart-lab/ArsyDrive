package com.glarry.filemanager.data.transfer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import com.glarry.filemanager.GlarryApp
import com.glarry.filemanager.MainActivity
import com.glarry.filemanager.R
import com.glarry.filemanager.core.common.Formatters
import com.glarry.filemanager.data.local.db.AppDatabase
import com.glarry.filemanager.data.backup.BackupRules
import com.glarry.filemanager.data.local.db.TransferEntity
import com.glarry.filemanager.domain.model.TransferDirection
import com.glarry.filemanager.domain.model.TransferStatus
import com.google.api.client.http.HttpResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Streams shared content while Android keeps the service's URI grants alive. */
class ShareUploadService : Service() {
    companion object {
        const val EMAIL = "email"
        const val PARENT = "parent"
        const val SESSION = "session"
        const val WIFI_ONLY = "wifiOnly"
        const val SKIP_IDENTICAL = "skipIdentical"
        private const val CANCEL = "com.cloud.arsynox.CANCEL_SHARED_UPLOAD"
        private const val CHANNEL = "shared_uploads"
        private const val NOTIFICATION = 7413
        private const val DONE_NOTIFICATION = 7414
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serial = Mutex()
    private val cancelRequested = AtomicBoolean(false)
    private var active = 0
    private var lastStart = 0
    private val dao by lazy { AppDatabase.getInstance(this).transferDao() }
    private val notifications get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val container get() = (application as GlarryApp).container
    private val provider get() = container.repository.driveProvider

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == CANCEL) {
            cancelRequested.set(true)
            scope.cancel()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        cancelRequested.set(false)
        val email = intent?.getStringExtra(EMAIL)
        val parent = intent?.getStringExtra(PARENT)
        val session = intent?.getStringExtra(SESSION)
        val clip = intent?.clipData
        val wifiOnly = intent?.getBooleanExtra(WIFI_ONLY, false) ?: false
        val skipIdentical = intent?.getBooleanExtra(SKIP_IDENTICAL, true) ?: true
        if (email == null || parent == null || session == null || clip == null || clip.itemCount == 0) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val uris = (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            .filter { it.scheme == "content" }
        if (uris.isEmpty()) { stopSelf(startId); return START_NOT_STICKY }
        if (Build.VERSION.SDK_INT >= 26) notifications.createNotificationChannel(
            NotificationChannel(CHANNEL, "Shared uploads", NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(
            NOTIFICATION,
            notification(
                title = "ArsyDrive shared upload",
                text = "Preparing ${uris.size} file(s)…",
                percent = 0,
                indeterminate = true
            )
        )
        active++
        scope.launch {
            try {
                serial.withLock { withContext(Dispatchers.IO) {
                    uploadAll(email, parent, session, uris, wifiOnly, skipIdentical)
                } }
            } finally {
                active--
                if (active == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelfResult(lastStart)
                }
            }
        }
        return START_REDELIVER_INTENT
    }

    private suspend fun uploadAll(
        email: String, parent: String, session: String, uris: List<Uri>, wifiOnly: Boolean, skipIdentical: Boolean
    ) {
        val transfers = uris.mapIndexed { index, uri ->
            val (name, size, mime) = try { metadata(uri) }
            catch (_: Exception) { Triple("shared_file_$index", 0L, "application/octet-stream") }
            TransferEntity("$session-$index", name, TransferDirection.UPLOAD.name, uri.toString(),
                parent, email, mime, size.coerceAtLeast(0), status = TransferStatus.QUEUED.name)
        }
        transfers.forEach { if (dao.get(it.id) == null) dao.upsert(it) }
        var finished = 0
        var uploadedOk = 0
        var failedCount = 0
        val totalCount = transfers.size
        val allSizesKnown = transfers.isNotEmpty() && transfers.all { it.totalBytes > 0L }
        val totalKnownBytes = if (allSizesKnown) transfers.sumOf { it.totalBytes } else 0L
        var accountedBytes = 0L
        try {
            for (entity in transfers) {
                currentCoroutineContext().ensureActive()
                val saved = dao.get(entity.id) ?: continue
                if (saved.status == TransferStatus.COMPLETED.name || saved.status == TransferStatus.CANCELLED.name) {
                    accountedBytes += entity.totalBytes.coerceAtLeast(0L)
                    finished++; continue
                }
                dao.updateStatus(entity.id, TransferStatus.RUNNING.name, null, System.currentTimeMillis())
                var error: Exception? = null
                var lastUpdate = 0L
                var resolvedSize = entity.totalBytes.coerceAtLeast(0L)
                for (attempt in 0..3) {
                    try {
                        waitForNetwork(entity.id, wifiOnly)
                        resolvedSize = upload(entity, skipIdentical) { bytes, realTotal ->
                            if (cancelRequested.get()) throw IOException("Upload cancelled")
                            val fileTotal = if (realTotal > 0L) realTotal else entity.totalBytes.coerceAtLeast(0L)
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 450L || (fileTotal > 0L && bytes >= fileTotal)) {
                                lastUpdate = now
                                scope.launch(Dispatchers.IO) {
                                    dao.updateProgress(entity.id, bytes, TransferStatus.RUNNING.name, now)
                                }
                                notifyUploadProgress(
                                    fileName = entity.name,
                                    fileIndex = finished + 1,
                                    totalCount = totalCount,
                                    fileBytes = bytes,
                                    fileTotal = fileTotal,
                                    accountedBytes = accountedBytes,
                                    allSizesKnown = allSizesKnown,
                                    totalKnownBytes = totalKnownBytes
                                )
                            }
                        }
                        error = null
                        break
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        error = e
                        val retry = when (e) {
                            is HttpResponseException -> e.statusCode == 429 || e.statusCode in 500..599
                            is IOException -> true
                            else -> false
                        }
                        if (!retry || attempt == 3 || cancelRequested.get() || isStopped(entity.id)) break
                        delay(5_000L shl attempt)
                    }
                }
                val finalSize = maxOf(resolvedSize, entity.totalBytes.coerceAtLeast(0L))
                if (dao.get(entity.id)?.status != TransferStatus.CANCELLED.name) {
                    if (error == null) {
                        uploadedOk++
                        dao.updateProgress(entity.id, finalSize,
                            TransferStatus.COMPLETED.name, System.currentTimeMillis())
                    } else {
                        failedCount++
                        dao.updateStatus(entity.id, TransferStatus.FAILED.name,
                            "Upload failed. Check access and share the file again if needed.", System.currentTimeMillis())
                    }
                }
                accountedBytes += if (allSizesKnown) entity.totalBytes.coerceAtLeast(0L) else finalSize
                finished++
                if (allSizesKnown && totalKnownBytes > 0L) {
                    notifyUploadProgress(
                        fileName = entity.name,
                        fileIndex = finished.coerceAtMost(totalCount),
                        totalCount = totalCount,
                        fileBytes = 0L,
                        fileTotal = 0L,
                        accountedBytes = accountedBytes,
                        allSizesKnown = true,
                        totalKnownBytes = totalKnownBytes
                    )
                }
            }
            if (uploadedOk > 0) {
                runCatching { container.driveSyncManager.enqueue(email) }
            }
            val doneTitle = if (failedCount == 0) "Upload complete • 100%" else "ArsyDrive upload finished"
            val summary = when {
                failedCount == 0 -> "${Formatters.formatProgressSummary(100)} • Uploaded $uploadedOk file(s)"
                uploadedOk == 0 -> "Could not upload $failedCount file(s)"
                else -> "Uploaded $uploadedOk file(s), $failedCount failed"
            }
            try {
                notifications.notify(
                    DONE_NOTIFICATION,
                    NotificationCompat.Builder(this, CHANNEL)
                        .setSmallIcon(R.mipmap.ic_launcher)
                        .setContentTitle(doneTitle)
                        .setContentText(summary)
                        .apply { if (failedCount == 0) setSubText("0% left") }
                        .setAutoCancel(true)
                        .setContentIntent(
                            PendingIntent.getActivity(
                                this, 0, Intent(this, MainActivity::class.java),
                                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                            )
                        )
                        .build()
                )
            } catch (_: SecurityException) { }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                transfers.forEach {
                    val row = dao.get(it.id)
                    if (row?.status == TransferStatus.RUNNING.name || row?.status == TransferStatus.QUEUED.name) {
                        dao.updateStatus(it.id, TransferStatus.CANCELLED.name, "Upload stopped", System.currentTimeMillis())
                    }
                }
            }
            throw e
        }
    }

    private suspend fun isStopped(id: String): Boolean =
        cancelRequested.get() || dao.get(id)?.status == TransferStatus.CANCELLED.name

    private suspend fun waitForNetwork(id: String, unmetered: Boolean) {
        val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        while (true) {
            currentCoroutineContext().ensureActive()
            if (isStopped(id)) throw IOException("Upload cancelled")
            val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                (!unmetered || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))) return
            try {
                notifications.notify(
                    NOTIFICATION,
                    notification(
                        title = "ArsyDrive shared upload",
                        text = "Waiting for connection…",
                        percent = 0,
                        indeterminate = true
                    )
                )
            } catch (_: SecurityException) { }
            delay(10_000)
        }
    }

    private suspend fun upload(
        entity: TransferEntity,
        skipIdentical: Boolean,
        progress: (bytes: Long, total: Long) -> Unit
    ): Long {
        val email = requireNotNull(entity.accountId)
        val uri = Uri.parse(entity.source)
        val digest = MessageDigest.getInstance("MD5")
        var size = 0L
        val input = contentResolver.openInputStream(uri) ?: error("Shared file is unavailable")
        input.use {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = it.read(buffer)
                if (n < 0) break
                if (n > 0) { digest.update(buffer, 0, n); size += n }
            }
        }
        val checksum = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        val existing = provider.findUploadByOperationId(email, entity.id).getOrThrow()
        val matching = existing ?: if (skipIdentical) {
            provider.findMatchingBackupFile(email, entity.destination, entity.name, checksum).getOrThrow()
        } else null
        val remote = matching ?: (contentResolver.openInputStream(uri) ?: error("Shared file is unavailable")).use {
            provider.uploadWithProgress(email, it, entity.name, entity.mimeType, entity.destination,
                entity.id, size) { bytes, _ -> progress(bytes, size) }.getOrThrow()
        }
        if (matching != null) progress(size, size)
        check(remote.id != null && BackupRules.matchesCopy(checksum, size, remote.md5Checksum, remote.getSize()) &&
            (entity.destination == "root" || remote.parents?.contains(entity.destination) == true)) {
            "Drive copy did not verify"
        }
        return size
    }

    private fun notifyUploadProgress(
        fileName: String,
        fileIndex: Int,
        totalCount: Int,
        fileBytes: Long,
        fileTotal: Long,
        accountedBytes: Long,
        allSizesKnown: Boolean,
        totalKnownBytes: Long
    ) {
        val note = if (allSizesKnown && totalKnownBytes > 0L) {
            val inFlight = if (fileTotal > 0L) fileBytes.coerceAtMost(fileTotal) else fileBytes.coerceAtLeast(0L)
            val overallBytes = (accountedBytes + inFlight).coerceIn(0L, totalKnownBytes)
            val percent = Formatters.progressPercent(overallBytes, totalKnownBytes)
            val remaining = 100 - percent
            val sizeDetail = "${Formatters.formatFileSize(overallBytes)} / ${Formatters.formatFileSize(totalKnownBytes)}"
            val summary = Formatters.formatProgressSummary(percent, sizeDetail)
            val title = if (totalCount == 1) {
                "Uploading $fileName • $percent%"
            } else {
                "Uploading ($fileIndex/$totalCount) • $percent%"
            }
            val bigText = if (totalCount == 1) summary else "$summary\n$fileName"
            notification(title, summary, percent, indeterminate = false, subText = "$remaining% left", bigText = bigText)
        } else if (fileTotal > 0L) {
            val percent = Formatters.progressPercent(fileBytes, fileTotal)
            val remaining = 100 - percent
            val sizeDetail = "${Formatters.formatFileSize(fileBytes)} / ${Formatters.formatFileSize(fileTotal)}"
            val summary = Formatters.formatProgressSummary(percent, sizeDetail)
            val title = if (totalCount == 1) {
                "Uploading $fileName • $percent%"
            } else {
                "Uploading ($fileIndex/$totalCount) • $percent%"
            }
            notification(title, summary, percent, indeterminate = false, subText = "$remaining% left", bigText = "$summary\n$fileName")
        } else {
            val text = if (fileBytes > 0L) "${Formatters.formatFileSize(fileBytes)} uploaded" else "Starting…"
            notification("Uploading ($fileIndex/$totalCount): $fileName", text, 0, indeterminate = true)
        }
        try { notifications.notify(NOTIFICATION, note) }
        catch (_: SecurityException) { }
    }

    private fun metadata(uri: Uri): Triple<String, Long, String> {
        var name = "shared_file"
        var size = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { if (it.moveToFirst()) {
                name = it.getString(0) ?: name
                if (!it.isNull(1)) size = it.getLong(1)
            } }
        val mime = contentResolver.getType(uri)?.takeUnless { it.startsWith("application/vnd.google-apps.") }
            ?: "application/octet-stream"
        return Triple(name, size, mime)
    }

    private fun notification(
        title: String,
        text: String,
        percent: Int,
        indeterminate: Boolean,
        subText: String? = null,
        bigText: String? = null
    ) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .apply {
                if (!subText.isNullOrBlank()) setSubText(subText)
                if (!bigText.isNullOrBlank()) setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            }
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .addAction(0, "Stop", PendingIntent.getService(this, 1, Intent(this, ShareUploadService::class.java).setAction(CANCEL),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        scope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
