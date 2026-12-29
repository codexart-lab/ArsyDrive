package com.glarry.filemanager.data.transfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.glarry.filemanager.GlarryApp
import com.glarry.filemanager.MainActivity
import com.glarry.filemanager.R
import com.glarry.filemanager.core.common.FileActions
import com.glarry.filemanager.core.common.Formatters
import com.glarry.filemanager.data.local.db.AppDatabase
import com.glarry.filemanager.data.local.db.TransferEntity
import com.glarry.filemanager.domain.model.TransferDirection
import com.glarry.filemanager.domain.model.TransferStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import com.google.api.client.http.HttpResponseException
import java.util.concurrent.atomic.AtomicLong
import com.glarry.filemanager.domain.operations.FileOperationManager

/**
 * Executes one queued transfer. Foreground service + WorkManager keep it alive when the
 * app is backgrounded or swiped away.
 */
class TransferWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        const val KEY_TRANSFER_ID = "transferId"
        const val CHANNEL_ID = "glarry_transfers"
        const val TAG = "glarry-transfer"
    }

    private val db by lazy { AppDatabase.getInstance(applicationContext) }
    private val dao by lazy { db.transferDao() }
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val id = inputData.getString(KEY_TRANSFER_ID) ?: "transfer"
        return foregroundInfo(notificationId(id), genericNotification())
    }

    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_TRANSFER_ID) ?: return Result.failure()
        val entity = dao.get(id) ?: return Result.failure()
        if (entity.status == TransferStatus.CANCELLED.name) return Result.success()

        val app = applicationContext as GlarryApp
        try {
            setForeground(foregroundInfo(notificationId(entity.id), progressNotification(entity, 0L, entity.totalBytes)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Some OEMs reject a foreground promotion; the transfer can still run in the
            // WorkManager job, so keep going instead of failing the whole transfer.
        }

        dao.updateStatus(id, TransferStatus.RUNNING.name, null, System.currentTimeMillis())

        var lastBytes = 0L
        val knownTotal = AtomicLong(entity.totalBytes.coerceAtLeast(0L))
        return try {
            coroutineScope {
                val progress = Channel<Long>(Channel.CONFLATED)
                val progressWriter = launch {
                    var lastPersist = 0L
                    for (bytes in progress) {
                        lastBytes = bytes
                        val now = System.currentTimeMillis()
                        val total = knownTotal.get()
                        if (now - lastPersist >= 500L || (total > 0 && bytes >= total)) {
                            lastPersist = now
                            dao.updateProgress(id, bytes, TransferStatus.RUNNING.name, now)
                            notify(entity, progressNotification(entity, bytes, total))
                        }
                    }
                }
                try {
                    val reportProgress: (Long) -> Unit = { bytes -> progress.trySend(bytes) }
                    val direction = try {
                        TransferDirection.valueOf(entity.direction)
                    } catch (e: IllegalArgumentException) {
                        throw IllegalStateException("Unsupported transfer direction", e)
                    }
                    when (direction) {
                        TransferDirection.LOCAL_COPY -> copyLocal(entity, move = false, reportProgress)
                        TransferDirection.LOCAL_MOVE -> copyLocal(entity, move = true, reportProgress)
                        TransferDirection.DOWNLOAD -> download(app, entity, knownTotal, reportProgress)
                        TransferDirection.UPLOAD -> upload(app, entity, knownTotal, reportProgress)
                    }
                } finally {
                    progress.close()
                }
                progressWriter.join()
            }
            currentCoroutineContext().ensureActive()
            val finalTotal = knownTotal.get()
            dao.updateProgress(
                id,
                if (finalTotal > 0L) finalTotal else lastBytes,
                TransferStatus.COMPLETED.name,
                System.currentTimeMillis()
            )
            notify(entity, completedNotification(entity))
            refreshQuota(app, entity)
            Result.success()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                if (dao.get(id)?.status != TransferStatus.CANCELLED.name) {
                    dao.updateStatus(id, TransferStatus.QUEUED.name, "Waiting to resume", System.currentTimeMillis())
                }
            }
            throw e
        } catch (e: Exception) {
            val transient = when (e) {
                is HttpResponseException -> e.statusCode == 429 || e.statusCode in 500..599
                is IOException -> true
                else -> false
            }
            if (transient && runAttemptCount < 4) {
                dao.updateStatus(id, TransferStatus.QUEUED.name, "Waiting to retry", System.currentTimeMillis())
                return Result.retry()
            }
            dao.updateStatus(
                id,
                TransferStatus.FAILED.name,
                e.message ?: "Transfer failed",
                System.currentTimeMillis()
            )
            notify(entity, failedNotification(entity, e.message))
            Result.failure()
        }
    }

    // ---- Operations -------------------------------------------------------------------------

    private suspend fun copyLocal(entity: TransferEntity, move: Boolean, onProgress: (Long) -> Unit) {
        val source = File(entity.source)
        val destinationDir = File(entity.destination)
        val operations = FileOperationManager()
        val copied = if (move) operations.moveItem(source, destinationDir, onProgress = onProgress)
        else operations.copyItem(source, destinationDir, onProgress = onProgress)
        val target = copied.getOrThrow()
        FileActions.scan(applicationContext, listOf(target.absolutePath))
    }

    private suspend fun download(
        app: GlarryApp,
        entity: TransferEntity,
        knownTotal: AtomicLong,
        onProgress: (Long) -> Unit
    ) {
        val email = entity.accountId ?: throw IllegalStateException("No Drive account for download")
        val destination = File(entity.destination)
        val file = app.container.repository.driveProvider.downloadWithProgress(
            email = email,
            fileId = entity.source,
            name = entity.name,
            mimeType = entity.mimeType,
            destDir = destination,
            onProgress = { bytes, total ->
                if (total > 0L) knownTotal.set(total)
                onProgress(bytes)
            },
            expectedSize = entity.totalBytes.takeIf { it > 0L },
            resumeId = entity.id
        ).getOrThrow()
        FileActions.scan(applicationContext, listOf(file.absolutePath))
    }

    private suspend fun upload(
        app: GlarryApp,
        entity: TransferEntity,
        knownTotal: AtomicLong,
        onProgress: (Long) -> Unit
    ) {
        val email = entity.accountId ?: throw IllegalStateException("No Drive account for upload")
        val provider = app.container.repository.driveProvider
        val existing = provider.findUploadByOperationId(email, entity.id).getOrThrow()
        if (existing != null) {
            if (existing.id.isNullOrBlank()) throw IllegalStateException("Reconciled Drive upload has no file id")
            val existingSize = existing.getSize()
            if (entity.totalBytes > 0L && existingSize != null && existingSize != entity.totalBytes) {
                throw IllegalStateException("Previously uploaded file size did not match this transfer")
            }
            val resolved = existingSize ?: entity.totalBytes
            if (resolved > 0L) knownTotal.set(resolved)
            onProgress(resolved)
            return
        }
        val uri = Uri.parse(entity.source)
        val input = applicationContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Could not open the selected file")
        input.use { stream ->
            val uploaded = provider.uploadWithProgress(
                email = email,
                input = stream,
                name = entity.name,
                mimeType = entity.mimeType,
                parentId = entity.destination,
                operationId = entity.id,
                size = entity.totalBytes
            ) { bytes, total ->
                if (total > 0L) knownTotal.set(total)
                onProgress(bytes)
            }.getOrThrow()
            if (uploaded.id.isNullOrBlank()) throw IllegalStateException("Drive did not confirm the uploaded file")
            val uploadedSize = uploaded.getSize()
            if (entity.totalBytes > 0L && uploadedSize != null && uploadedSize != entity.totalBytes) {
                throw IllegalStateException("Uploaded file size did not match the selected file")
            }
            val resolved = uploadedSize ?: entity.totalBytes
            if (resolved > 0L) knownTotal.set(resolved)
            onProgress(resolved)
        }
    }

    private suspend fun refreshQuota(app: GlarryApp, entity: TransferEntity) {
        val email = entity.accountId ?: return
        if (entity.direction == TransferDirection.UPLOAD.name ||
            entity.direction == TransferDirection.DOWNLOAD.name
        ) {
            app.container.repository.driveProvider.about(email).onSuccess {
                app.container.repository.accountManager.updateQuota(
                    email,
                    it.totalBytes,
                    it.usedBytes
                )
            }
        }
    }

    // ---- Notifications ----------------------------------------------------------------------

    private fun foregroundInfo(id: Int, notification: Notification): ForegroundInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                id,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(id, notification)
        }
    }

    private fun genericNotification(): Notification =
        baseNotification()
            .setContentTitle("ArsyDrive transfer")
            .setContentText("Preparing…")
            .setProgress(0, 0, true)
            .build()

    private fun progressNotification(entity: TransferEntity, bytes: Long, totalBytes: Long): Notification {
        val action = when (entity.direction) {
            TransferDirection.UPLOAD.name -> "Uploading"
            TransferDirection.DOWNLOAD.name -> "Downloading"
            TransferDirection.LOCAL_MOVE.name -> "Moving"
            else -> "Copying"
        }
        val effectiveTotal = totalBytes.coerceAtLeast(0L)
        val builder = baseNotification().setOngoing(true)
        if (effectiveTotal > 0L) {
            val percent = Formatters.progressPercent(bytes, effectiveTotal)
            val remaining = 100 - percent
            val sizeDetail = "${Formatters.formatFileSize(bytes)} / ${Formatters.formatFileSize(effectiveTotal)}"
            val summary = Formatters.formatProgressSummary(percent, sizeDetail)
            builder
                .setContentTitle("$action ${entity.name} • $percent%")
                .setContentText(summary)
                .setSubText("$remaining% left")
                .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
                .setProgress(100, percent, false)
        } else {
            val text = if (bytes > 0L) "${Formatters.formatFileSize(bytes)} transferred" else "Starting…"
            builder
                .setContentTitle("$action ${entity.name}")
                .setContentText(text)
                .setProgress(100, 0, true)
        }
        return builder.build()
    }

    private fun completedNotification(entity: TransferEntity): Notification {
        val label = when (entity.direction) {
            TransferDirection.UPLOAD.name -> "Upload complete"
            TransferDirection.DOWNLOAD.name -> "Download complete"
            TransferDirection.LOCAL_MOVE.name -> "Move complete"
            else -> "Copy complete"
        }
        return baseNotification()
            .setContentTitle("$label • 100%")
            .setContentText("${Formatters.formatProgressSummary(100)} • ${entity.name}")
            .setSubText("0% left")
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .build()
    }

    private fun failedNotification(entity: TransferEntity, error: String?): Notification =
        baseNotification()
            .setContentTitle("Transfer failed")
            .setContentText("${entity.name} • ${error ?: "Unknown error"}")
            .setOngoing(false)
            .setAutoCancel(true)
            .build()

    private fun baseNotification(): NotificationCompat.Builder {
        val openApp = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
    }

    private fun notify(entity: TransferEntity, notification: Notification) {
        try {
            NotificationManagerCompat.from(applicationContext)
                .notify(notificationId(entity.id), notification)
        } catch (e: SecurityException) {
            // Notification permission not granted; the transfer still continues.
        }
    }

    private fun notificationId(id: String = "transfer"): Int = (id.hashCode() and 0x7fffffff).let {
        if (it == 0) 1 else it
    }

    private fun uniqueTarget(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$base ($index)$ext")
            index++
        }
        return candidate
    }
}
