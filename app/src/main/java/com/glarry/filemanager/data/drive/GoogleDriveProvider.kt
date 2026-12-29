package com.glarry.filemanager.data.drive

import android.content.Context
import com.glarry.filemanager.domain.model.StorageItem
import com.glarry.filemanager.domain.model.StorageProviderType
import com.google.api.client.googleapis.media.MediaHttpDownloaderProgressListener
import com.google.api.client.googleapis.media.MediaHttpUploaderProgressListener
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.http.HttpResponseException
import com.google.api.client.http.InputStreamContent
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.model.Permission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID
import java.security.MessageDigest
import com.google.api.services.drive.model.File as DriveFile

enum class DriveSection(val label: String) {
    MY_DRIVE("My Drive"),
    PHOTOS("Photos"),
    VIDEOS("Videos"),
    APK("APK"),
    ZIP("ZIP"),
    RECENT("Recent"),
    STARRED("Starred"),
    SHARED("Shared with me"),
    TRASH("Trash")
}

data class DrivePage(val items: List<StorageItem>, val nextPageToken: String?)

/** Metadata captured by the offline Drive index. Contents are never downloaded here. */
data class DriveIndexEntry(
    val fileId: String,
    val parentId: String?,
    val name: String,
    val mimeType: String,
    val extension: String,
    val size: Long,
    val modifiedAt: Long,
    val createdAt: Long,
    val thumbnailLink: String?,
    val isFolder: Boolean,
    val isTrashed: Boolean,
    val isStarred: Boolean,
    val isShared: Boolean,
    val webViewLink: String?
)

data class DriveChangesPage(
    val changed: List<DriveIndexEntry>,
    val removedIds: List<String>,
    val nextPageToken: String?,
    val newStartPageToken: String?
)

data class DriveAbout(
    val email: String,
    val displayName: String,
    val photoUrl: String?,
    val totalBytes: Long,
    val usedBytes: Long
)

class GoogleDriveProvider(
    private val context: Context,
    private val accountManager: DriveAccountManager
) {

    companion object {
        const val FOLDER_MIME = "application/vnd.google-apps.folder"
        private const val GOOGLE_APPS_PREFIX = "application/vnd.google-apps."
        private const val ITEM_FIELDS =
            "id,name,mimeType,size,md5Checksum,modifiedTime,createdTime,thumbnailLink,fileExtension,starred,webViewLink,parents,ownedByMe,trashed"
        private const val FIELDS =
            "nextPageToken, files(id,name,mimeType,size,modifiedTime,createdTime,thumbnailLink,fileExtension,starred,webViewLink,parents,ownedByMe,trashed)"
        private const val CHANGE_FIELDS =
            "nextPageToken, newStartPageToken, changes(removed, file(id,name,mimeType,size,modifiedTime,createdTime,thumbnailLink,fileExtension,starred,webViewLink,parents,ownedByMe,trashed))"
        private const val DEFAULT_QUOTA = 15L * 1024 * 1024 * 1024

        fun mediaUrl(fileId: String) = "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"

        /** Higher resolution thumbnail than Drive's default 220px. */
        fun sharpThumbnail(link: String?): String? =
            link?.replace(Regex("=s\\d+$"), "=s400")
    }

    private fun service(token: String): Drive =
        Drive.Builder(
            NetHttpTransport(),
            GsonFactory.getDefaultInstance(),
            HttpRequestInitializer { request ->
                request.headers.setAuthorization("Bearer $token")
                request.setConnectTimeout(20_000)
                request.setReadTimeout(60_000)
            }
        ).setApplicationName("ArsyDrive").build()

    /**
     * Runs a Drive call with a valid token. If Google answers 401 (token expired/revoked)
     * we silently ask for a fresh token and retry exactly once.
     */
    private suspend fun <T> call(email: String, block: (Drive) -> T): Result<T> =
        withContext(Dispatchers.IO) {
            try {
                val first = accountManager.getToken(email)
                try {
                    Result.success(block(service(first)))
                } catch (e: HttpResponseException) {
                    if (e.statusCode == 401) {
                        val fresh = accountManager.getToken(email, forceRefresh = true)
                        Result.success(block(service(fresh)))
                    } else {
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun toItem(file: DriveFile, parentId: String, email: String): StorageItem {
        val mime = file.mimeType ?: "application/octet-stream"
        val isDir = mime == FOLDER_MIME
        val ext = file.fileExtension ?: file.name.substringAfterLast('.', "")
        return StorageItem(
            id = "drive_${file.id}",
            provider = StorageProviderType.GOOGLE_DRIVE,
            accountId = email,
            parentId = parentId,
            name = file.name,
            path = "Google Drive/${file.name}",
            uriString = "gdrive://${file.id}",
            mimeType = mime,
            extension = ext,
            size = file.getSize() ?: 0L,
            modifiedAt = file.modifiedTime?.value ?: System.currentTimeMillis(),
            isDirectory = isDir,
            thumbnailUri = sharpThumbnail(file.thumbnailLink),
            isFavorite = file.starred == true
        )
    }

    private fun toIndexEntry(file: DriveFile, sharedPass: Boolean = false, rootId: String? = null): DriveIndexEntry {
        val mime = file.mimeType ?: "application/octet-stream"
        val rawParent = file.parents?.firstOrNull()
        return DriveIndexEntry(
            fileId = file.id,
            parentId = if (rawParent != null && rawParent == rootId) "root" else rawParent,
            name = file.name ?: "(untitled)",
            mimeType = mime,
            extension = file.fileExtension ?: file.name?.substringAfterLast('.', "") ?: "",
            size = file.getSize() ?: 0L,
            modifiedAt = file.modifiedTime?.value ?: 0L,
            createdAt = file.createdTime?.value ?: file.modifiedTime?.value ?: 0L,
            thumbnailLink = sharpThumbnail(file.thumbnailLink),
            isFolder = mime == FOLDER_MIME,
            isTrashed = file.trashed == true,
            isStarred = file.starred == true,
            isShared = sharedPass || file.ownedByMe == false,
            webViewLink = file.webViewLink
        )
    }

    /**
     * Returns every file/folder in the account. [sharedWithMe] performs the separate
     * "Shared with me" pass; the normal pass covers My Drive.
     */
    suspend fun listAllFiles(
        email: String,
        sharedWithMe: Boolean = false,
        onProgress: (loaded: Int) -> Unit = {}
    ): Result<List<DriveIndexEntry>> = call(email) { drive ->
        val out = mutableListOf<DriveIndexEntry>()
        val rootId = runCatching {
            drive.files().get("root").setFields("id").execute().id
        }.getOrNull()
        var pageToken: String? = null
        do {
            val request = drive.files().list()
                .setQ(
                    if (sharedWithMe) "sharedWithMe = true and trashed = false"
                    else "trashed = false"
                )
                .setOrderBy("modifiedTime desc")
                .setPageSize(1000)
                .setPageToken(pageToken)
                .setFields(FIELDS)
            val page = request.execute()
            page.files?.forEach { file ->
                if (!file.id.isNullOrBlank()) out += toIndexEntry(file, sharedWithMe, rootId)
            }
            pageToken = page.nextPageToken
            onProgress(out.size)
        } while (pageToken != null)
        out
    }

    /** Token used by the Drive Changes API for incremental syncs. */
    suspend fun startChangeToken(email: String): Result<String> = call(email) { drive ->
        drive.changes().getStartPageToken().setFields("startPageToken").execute().startPageToken
    }

    /** One page of Drive changes. Removed and trashed files are returned as removed IDs. */
    suspend fun listChanges(email: String, pageToken: String): Result<DriveChangesPage> =
        call(email) { drive ->
            val rootId = runCatching {
                drive.files().get("root").setFields("id").execute().id
            }.getOrNull()
            val page = drive.changes().list(pageToken)
                .setIncludeRemoved(true)
                .setPageSize(1000)
                .setFields(CHANGE_FIELDS)
                .execute()
            val changed = mutableListOf<DriveIndexEntry>()
            val removed = mutableListOf<String>()
            page.changes?.forEach { change ->
                val file = change.file
                if (change.removed == true || file == null || file.trashed == true) {
                    file?.id?.let { removed += it }
                } else if (!file.id.isNullOrBlank()) {
                    changed += toIndexEntry(file, rootId = rootId)
                }
            }
            DriveChangesPage(changed, removed, page.nextPageToken, page.newStartPageToken)
        }

    suspend fun listFolder(
        email: String,
        folderId: String = "root",
        pageToken: String? = null
    ): Result<DrivePage> = call(email) { drive ->
        val r = drive.files().list()
            .setQ("'$folderId' in parents and trashed = false")
            .setOrderBy("folder,name_natural")
            .setPageSize(100)
            .setPageToken(pageToken)
            .setFields(FIELDS)
            .execute()
        DrivePage((r.files ?: emptyList()).map { toItem(it, folderId, email) }, r.nextPageToken)
    }

    suspend fun listSection(
        email: String,
        section: DriveSection,
        pageToken: String? = null
    ): Result<DrivePage> = call(email) { drive ->
        val notFolder = "mimeType != '$FOLDER_MIME'"
        val (query, order) = when (section) {
            DriveSection.MY_DRIVE -> "'root' in parents and trashed = false" to "folder,name_natural"
            DriveSection.PHOTOS -> "mimeType contains 'image/' and trashed = false" to "modifiedTime desc"
            DriveSection.VIDEOS -> "mimeType contains 'video/' and trashed = false" to "modifiedTime desc"
            DriveSection.APK -> "(mimeType = 'application/vnd.android.package-archive' or name contains '.apk') and trashed = false" to "modifiedTime desc"
            DriveSection.ZIP -> "(mimeType = 'application/zip' or mimeType = 'application/x-zip-compressed' or name contains '.zip') and trashed = false" to "modifiedTime desc"
            DriveSection.RECENT -> "$notFolder and trashed = false" to "modifiedTime desc"
            DriveSection.STARRED -> "starred = true and trashed = false" to "folder,name_natural"
            DriveSection.SHARED -> "sharedWithMe = true and trashed = false" to "modifiedTime desc"
            DriveSection.TRASH -> "trashed = true" to "modifiedTime desc"
        }
        val r = drive.files().list()
            .setQ(query)
            .setOrderBy(order)
            .setPageSize(if (section == DriveSection.PHOTOS || section == DriveSection.VIDEOS) 120 else 60)
            .setPageToken(pageToken)
            .setFields(FIELDS)
            .execute()
        DrivePage((r.files ?: emptyList()).map { toItem(it, "root", email) }, r.nextPageToken)
    }

    /** Every photo AND video in the whole Drive (used by the Gallery > Drive tab). */
    suspend fun listAllMedia(email: String, pageToken: String? = null): Result<DrivePage> =
        call(email) { drive ->
            val r = drive.files().list()
                .setQ("(mimeType contains 'image/' or mimeType contains 'video/') and trashed = false")
                .setOrderBy("modifiedTime desc")
                .setPageSize(120)
                .setPageToken(pageToken)
                .setFields(FIELDS)
                .execute()
            DrivePage((r.files ?: emptyList()).map { toItem(it, "root", email) }, r.nextPageToken)
        }

    suspend fun search(email: String, query: String): Result<DrivePage> = call(email) { drive ->
        val safe = query.replace("\\", "\\\\").replace("'", "\\'")
        val r = drive.files().list()
            .setQ("name contains '$safe' and trashed = false")
            .setPageSize(60)
            .setFields(FIELDS)
            .execute()
        DrivePage((r.files ?: emptyList()).map { toItem(it, "root", email) }, r.nextPageToken)
    }

    /** Identity + real storage quota for the signed-in account. */
    suspend fun about(email: String): Result<DriveAbout> = call(email) { drive -> readAbout(drive, email) }

    /** Used right after sign-in, when we only have a token and don't know the email yet. */
    suspend fun aboutWithToken(token: String): Result<DriveAbout> = withContext(Dispatchers.IO) {
        try {
            Result.success(readAbout(service(token), null))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun readAbout(drive: Drive, knownEmail: String?): DriveAbout {
        val about = drive.about().get()
            .setFields("user(displayName,emailAddress,photoLink),storageQuota(limit,usage)")
            .execute()
        val email = about.user?.emailAddress ?: knownEmail
            ?: throw IllegalStateException("Google did not return an email address")
        return DriveAbout(
            email = email,
            displayName = about.user?.displayName ?: email.substringBefore('@'),
            photoUrl = about.user?.photoLink,
            totalBytes = about.storageQuota?.limit ?: DEFAULT_QUOTA,
            usedBytes = about.storageQuota?.usage ?: 0L
        )
    }

    /** Downloads a file (Google Docs/Sheets/Slides are exported as PDF). */
    suspend fun download(email: String, item: StorageItem, destDir: File): Result<File> =
        downloadWithProgress(
            email,
            item.id.removePrefix("drive_"),
            item.name,
            item.mimeType,
            destDir,
            onProgress = { _, _ -> }
        )

    suspend fun download(
        email: String,
        fileId: String,
        name: String,
        mimeType: String,
        destDir: File
    ): Result<File> = downloadWithProgress(
        email, fileId, name, mimeType, destDir, onProgress = { _, _ -> }
    )

    suspend fun downloadWithProgress(
        email: String,
        fileId: String,
        name: String,
        mimeType: String,
        destDir: File,
        onProgress: (bytes: Long, total: Long) -> Unit,
        expectedSize: Long? = null,
        resumeId: String? = null
    ): Result<File> {
        if (resumeId != null && !mimeType.startsWith(GOOGLE_APPS_PREFIX)) {
            return downloadResumable(email, fileId, name, destDir, resumeId, onProgress)
        }
        return call(email) { drive ->
        val isNativeGoogleFile = mimeType.startsWith(GOOGLE_APPS_PREFIX) && mimeType != FOLDER_MIME
        val requestedName = if (isNativeGoogleFile && !name.endsWith(".pdf", true)) "$name.pdf" else name
        val fileName = requestedName.replace('/', '_').replace('\\', '_').let {
            if (it.isBlank() || it == "." || it == "..") "download_${fileId}.bin" else it
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw IllegalStateException("Could not create the download folder")
        }
        if (!destDir.isDirectory || !destDir.canWrite()) {
            throw IllegalStateException("Download folder is unavailable or not writable")
        }
        val dest = uniqueFile(destDir, fileName)
        val partial = File(destDir, ".${dest.name}.${UUID.randomUUID()}.partial")
        try {
            FileOutputStream(partial).use { out ->
                if (isNativeGoogleFile) {
                    val request = drive.files().export(fileId, "application/pdf")
                    request.mediaHttpDownloader?.apply {
                        isDirectDownloadEnabled = false
                        progressListener = MediaHttpDownloaderProgressListener { downloader ->
                            onProgress(downloader.numBytesDownloaded.toLong(), 0L)
                        }
                    }
                    request.executeMediaAndDownloadTo(out)
                } else {
                    val request = drive.files().get(fileId)
                    request.mediaHttpDownloader?.apply {
                        isDirectDownloadEnabled = false
                        progressListener = MediaHttpDownloaderProgressListener { downloader ->
                            onProgress(downloader.numBytesDownloaded.toLong(), 0L)
                        }
                    }
                    request.executeMediaAndDownloadTo(out)
                }
                out.fd.sync()
            }
            if (!isNativeGoogleFile && expectedSize != null && expectedSize > 0 && partial.length() != expectedSize) {
                throw IllegalStateException("Downloaded file size did not match Drive metadata")
            }
            if (!partial.renameTo(dest)) throw IllegalStateException("Could not publish the verified download")
            dest
        } finally {
            if (partial.exists()) partial.delete()
        }
        }
    }

    private suspend fun downloadResumable(
        email: String, fileId: String, name: String, destDir: File, resumeId: String,
        onProgress: (Long, Long) -> Unit
    ): Result<File> {
        val coroutine = currentCoroutineContext()
        return call(email) { drive ->
            require(resumeId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
            val meta = drive.files().get(fileId).setFields("size,md5Checksum").execute()
            val size = meta.getSize() ?: error("Drive did not provide the file size")
            val checksum = meta.md5Checksum?.lowercase()?.takeIf { it.matches(Regex("[a-f0-9]{32}")) }
                ?: error("Drive did not provide a checksum for this file")
            check(destDir.isDirectory || destDir.mkdirs()) { "Download folder is unavailable" }
            check(destDir.canWrite()) { "Download folder is not writable" }
            val partial = File(destDir, ".glarry-download-$resumeId-$checksum.partial")
            check(!java.nio.file.Files.isSymbolicLink(partial.toPath())) { "Invalid download staging file" }
            if (!partial.exists()) check(partial.createNewFile()) { "Could not create download staging file" }
            var offset = partial.length()
            check(offset <= size) { "Partial download is larger than the Drive file" }
            if (offset < size) {
                val request = drive.files().get(fileId)
                if (offset > 0) request.requestHeaders.setRange("bytes=$offset-")
                val response = request.executeMedia()
                try {
                    val append = offset > 0 && response.statusCode == 206
                    if (append) check(response.headers.contentRange?.startsWith("bytes $offset-") == true) {
                        "Drive returned an unexpected download range"
                    }
                    if (!append) offset = 0
                    FileOutputStream(partial, append).use { output ->
                        response.content.use { input ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var written = offset
                            while (true) {
                                coroutine.ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count > 0) {
                                    output.write(buffer, 0, count)
                                    written += count
                                    onProgress(written, size)
                                }
                            }
                        }
                        output.fd.sync()
                    }
                } finally { response.disconnect() }
            }
            check(partial.length() == size) { "Downloaded file size did not match Drive" }
            val digest = MessageDigest.getInstance("MD5")
            partial.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    coroutine.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > 0) digest.update(buffer, 0, count)
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            if (actual != checksum) {
                partial.delete()
                error("Downloaded file checksum did not match Drive")
            }
            val safeName = name.replace('/', '_').replace('\\', '_').takeUnless {
                it.isBlank() || it == "." || it == ".."
            } ?: "download_$fileId.bin"
            coroutine.ensureActive()
            val destination = uniqueFile(destDir, safeName)
            check(!destination.exists() && partial.renameTo(destination)) { "Could not publish verified download" }
            destination
        }
    }

    /** Resumable upload with progress. Used by the background Transfer Center. */
    suspend fun findUploadByOperationId(email: String, operationId: String): Result<DriveFile?> = call(email) { drive ->
        require(operationId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid upload operation id" }
        drive.files().list()
            .setQ("appProperties has { key='glarryOperationId' and value='$operationId' } and trashed = false")
            .setPageSize(10)
            .setFields("files($ITEM_FIELDS)")
            .execute()
            .files
            ?.firstOrNull()
    }

    suspend fun getBackupFile(email: String, id: String): Result<DriveFile> = call(email) { drive ->
        drive.files().get(id).setFields("id,name,size,md5Checksum,trashed,parents").execute()
    }

    /** Finds an identical binary file in the chosen folder without changing existing files. */
    suspend fun findMatchingBackupFile(
        email: String, parent: String, name: String, md5: String
    ): Result<DriveFile?> = call(email) { drive ->
        val escaped = name.replace("\\", "\\\\").replace("'", "\\'")
        var token: String? = null
        var match: DriveFile? = null
        do {
            val page = drive.files().list()
                .setQ("'$parent' in parents and name = '$escaped' and trashed = false")
                .setFields("nextPageToken,files($ITEM_FIELDS)").setPageSize(100).setPageToken(token).execute()
            match = page.files?.firstOrNull { it.md5Checksum.equals(md5, ignoreCase = true) }
            token = page.nextPageToken
        } while (match == null && token != null)
        match
    }

    suspend fun uploadWithProgress(
        email: String,
        input: InputStream,
        name: String,
        mimeType: String,
        parentId: String,
        operationId: String,
        size: Long,
        modifiedAt: Long? = null,
        onProgress: (bytes: Long, total: Long) -> Unit
    ): Result<DriveFile> = call(email) { drive ->
        require(operationId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid upload operation id" }
        // WorkManager retries reuse the persistent transfer id. Reconcile a previous
        // ambiguous create before reading the source stream or starting another upload.
        val existing = drive.files().list()
            .setQ("appProperties has { key='glarryOperationId' and value='$operationId' } and trashed = false")
            .setPageSize(10)
            .setFields("files($ITEM_FIELDS)")
            .execute()
            .files
            ?.firstOrNull()
        if (existing != null) return@call existing

        val metadata = DriveFile()
            .setName(name)
            .setMimeType(mimeType)
            .setParents(listOf(parentId))
            .setAppProperties(mapOf("glarryOperationId" to operationId))
        if (modifiedAt != null && modifiedAt > 0) {
            metadata.modifiedTime = com.google.api.client.util.DateTime(modifiedAt)
        }
        val content = InputStreamContent(mimeType, input).apply {
            if (size > 0) length = size
        }
        val request = drive.files().create(metadata, content).setFields(ITEM_FIELDS)
        request.mediaHttpUploader?.apply {
            isDirectUploadEnabled = false
            progressListener = MediaHttpUploaderProgressListener { uploader ->
                onProgress(uploader.numBytesUploaded.toLong(), size)
            }
        }
        request.execute()
    }

    suspend fun createFolder(email: String, name: String, parentId: String): Result<StorageItem> =
        call(email) { drive ->
            val metadata = DriveFile()
                .setName(name)
                .setMimeType(FOLDER_MIME)
                .setParents(listOf(parentId))
            val created = drive.files().create(metadata).setFields(ITEM_FIELDS).execute()
            toItem(created, parentId, email)
        }

    /** Reuses only folders created for this backup operation, including after a retry. */
    suspend fun ensureBackupFolder(
        email: String, parentId: String, name: String, operationId: String
    ): Result<String> = call(email) { drive ->
        require(operationId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val existing = drive.files().list()
            .setQ("appProperties has { key='glarryOperationId' and value='$operationId' } and trashed = false")
            .setFields("files(id,mimeType,parents)")
            .setPageSize(10).execute().files?.firstOrNull()
        if (existing != null) {
            check(existing.mimeType == FOLDER_MIME && (parentId == "root" || existing.parents?.contains(parentId) == true)) {
                "The backup folder was moved or changed"
            }
            existing.id ?: error("Drive returned no folder ID")
        } else {
            val folder = DriveFile().setName(name).setMimeType(FOLDER_MIME)
                .setParents(listOf(parentId))
                .setAppProperties(mapOf("glarryOperationId" to operationId))
            drive.files().create(folder).setFields("id").execute().id
                ?: error("Drive did not confirm the folder")
        }
    }

    suspend fun rename(email: String, fileId: String, newName: String): Result<StorageItem> =
        call(email) { drive ->
            val updated = drive.files()
                .update(fileId, DriveFile().setName(newName))
                .setFields(ITEM_FIELDS)
                .execute()
            toItem(updated, updated.parents?.firstOrNull() ?: "root", email)
        }

    suspend fun move(email: String, fileId: String, newParentId: String): Result<StorageItem> =
        call(email) { drive ->
            val current = drive.files().get(fileId).setFields("parents").execute()
            val oldParents = current.parents?.joinToString(",") ?: "root"
            val updated = drive.files()
                .update(fileId, DriveFile())
                .setAddParents(newParentId)
                .setRemoveParents(oldParents)
                .setFields(ITEM_FIELDS)
                .execute()
            toItem(updated, newParentId, email)
        }

    suspend fun copyFile(
        email: String,
        fileId: String,
        newName: String,
        parentId: String
    ): Result<StorageItem> = call(email) { drive ->
        val body = DriveFile().setName(newName).setParents(listOf(parentId))
        val copied = drive.files().copy(fileId, body).setFields(ITEM_FIELDS).execute()
        toItem(copied, parentId, email)
    }

    /** Creates an anyone-with-the-link reader permission and returns the share URL. */
    suspend fun shareLink(email: String, fileId: String): Result<String> = call(email) { drive ->
        val permission = Permission().setType("anyone").setRole("reader")
        drive.permissions().create(fileId, permission).setFields("id").execute()
        val file = drive.files().get(fileId).setFields("webViewLink").execute()
        file.webViewLink ?: "https://drive.google.com/file/d/$fileId/view"
    }

    /** Moves a file out of Drive trash. */
    suspend fun restore(email: String, fileId: String): Result<Boolean> = call(email) { drive ->
        drive.files().update(fileId, DriveFile().setTrashed(false)).setFields("id").execute()
        true
    }

    /** Permanently deletes a file. Only used from the Trash section. */
    suspend fun deleteForever(email: String, fileId: String): Result<Boolean> = call(email) { drive ->
        drive.files().delete(fileId).execute()
        true
    }

    /** Moves to Drive trash (recoverable for 30 days) rather than deleting forever. */
    suspend fun trash(email: String, fileId: String): Result<Boolean> = call(email) { drive ->
        drive.files().update(fileId, DriveFile().setTrashed(true)).setFields("id").execute()
        true
    }

    suspend fun accessToken(email: String): String? = try {
        accountManager.getToken(email)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = if (name.contains('.')) ".${name.substringAfterLast('.')}" else ""
        var i = 1
        while (f.exists()) { f = File(dir, "$base ($i)$ext"); i++ }
        return f
    }
}
