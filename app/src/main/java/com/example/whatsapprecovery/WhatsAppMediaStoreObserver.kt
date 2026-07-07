package com.example.whatsapprecovery

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class WhatsAppMediaStoreObserver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onMediaDetected: suspend (BackedUpMedia) -> Unit
) : ContentObserver(Handler(Looper.getMainLooper())) {

    companion object {
        private const val TAG = "WhatsAppMediaObserver"

        // Search only recently added files after MediaStore sends a change.
        private const val RECENT_FILE_WINDOW_SECONDS = 5 * 60L

        // Prevent the same file from being processed repeatedly.
        private const val PROCESSED_CACHE_LIFETIME_MS = 10 * 60 * 1000L

        private const val MAX_ROWS_TO_CHECK = 40
        private const val COPY_ATTEMPTS = 5
        private const val COPY_RETRY_DELAY_MS = 300L
    }

    private val resolver: ContentResolver
        get() = context.contentResolver

    private val filesUri: Uri =
        MediaStore.Files.getContentUri("external")

    /*
     * Key: MediaStore URI + file size + modification time
     * Value: time when the file was processed
     */
    private val processedFiles =
        ConcurrentHashMap<String, Long>()

    private val filesBeingProcessed =
        ConcurrentHashMap.newKeySet<String>()

    // Prevent duplicate ContentObserver callbacks from starting two polling jobs
    // for the same MediaStore item URI.
    private val activeUriJobs =
        ConcurrentHashMap.newKeySet<String>()

    private var isRegistered = false

    /**
     * Start observing shared Android media.
     */
    fun register() {
        if (isRegistered) {
            return
        }

        try {
            /*
             * Registering all collections improves reliability because
             * different devices may send the callback through different URIs.
             */
            resolver.registerContentObserver(
                filesUri,
                true,
                this
            )

            resolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                this
            )

            resolver.registerContentObserver(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                true,
                this
            )

            resolver.registerContentObserver(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                true,
                this
            )

            isRegistered = true

            Log.d(
                TAG,
                "✅ WhatsApp MediaStore observer registered"
            )

        } catch (exception: Exception) {
            Log.e(
                TAG,
                "❌ Could not register MediaStore observer",
                exception
            )
        }
    }

    /**
     * Stop observing MediaStore.
     */
    fun unregister() {
        if (!isRegistered) {
            return
        }

        try {
            /*
             * One unregister call removes all registrations associated
             * with this ContentObserver instance.
             */
            resolver.unregisterContentObserver(this)

            Log.d(
                TAG,
                "WhatsApp MediaStore observer unregistered"
            )

        } catch (exception: Exception) {
            Log.e(
                TAG,
                "Error while unregistering MediaStore observer",
                exception
            )

        } finally {
            isRegistered = false
        }
    }

    private fun isOutgoingWhatsAppMediaPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false

        val normalizedPath = path.replace("\\", "/")

        return normalizedPath.contains(
            "/Sent/",
            ignoreCase = true
        ) ||
                normalizedPath.endsWith(
                    "/Sent",
                    ignoreCase = true
                )
    }

    override fun onChange(selfChange: Boolean) {
        super.onChange(selfChange)

        // Some devices report a change without a specific item URI.
        handleMediaStoreChange(null)
    }

    override fun onChange(
        selfChange: Boolean,
        uri: Uri?
    ) {
        /*
         * Do not call super.onChange(selfChange, uri) here. Android's
         * default implementation forwards to onChange(selfChange), which
         * would make us process the same MediaStore event twice.
         */
        if (uri == null) {
            handleMediaStoreChange(null)
            return
        }

        Log.d(TAG, "MediaStore changed: $uri")

        if (isSpecificMediaItemUri(uri)) {
            handleChangedMediaUri(uri)
        } else {
            // A collection URI cannot safely be queried as one exact row.
            handleMediaStoreChange(uri)
        }
    }

    private fun isSpecificMediaItemUri(uri: Uri): Boolean {
        return uri.lastPathSegment?.toLongOrNull() != null
    }
    /**
     * Called when Android reports a MediaStore change.
     */
    private fun handleMediaStoreChange(changedUri: Uri?) {
        Log.d(
            TAG,
            "MediaStore changed: ${changedUri ?: "unknown URI"}"
        )

        scope.launch(Dispatchers.IO) {
            try {
                cleanProcessedCache()

                val rows = queryRecentWhatsAppMedia()

                for (row in rows) {
                    processMediaRow(row)
                }

            } catch (securityException: SecurityException) {
                Log.e(
                    TAG,
                    "❌ Media permission denied. " +
                            "Check READ_MEDIA permissions.",
                    securityException
                )

            } catch (exception: Exception) {
                Log.e(
                    TAG,
                    "❌ MediaStore processing error",
                    exception
                )
            }
        }
    }

    /**
     * Query recently created WhatsApp and WhatsApp Business media.
     */
    @Suppress("DEPRECATION")
    private fun queryRecentWhatsAppMedia(): List<MediaRow> {
        val pathColumn =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.MediaColumns.RELATIVE_PATH
            } else {
                MediaStore.MediaColumns.DATA
            }

        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            pathColumn,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.IS_PENDING)
        }

        val minimumDateAdded =
            (System.currentTimeMillis() / 1000L) -
                    RECENT_FILE_WINDOW_SECONDS

        val selection = buildString {
            append("(")
            append("$pathColumn LIKE ?")
            append(" OR $pathColumn LIKE ?")
            append(" OR $pathColumn LIKE ?")
            append(" OR $pathColumn LIKE ?")
            append(")")
            append(" AND ")
            append("${MediaStore.MediaColumns.DATE_ADDED} >= ?")
        }

        val selectionArgs = arrayOf(
            "%Android/media/com.whatsapp/WhatsApp/Media/%",
            "%Android/media/com.whatsapp.w4b/WhatsApp Business/Media/%",
            "%/WhatsApp/Media/%",
            "%/WhatsApp Business/Media/%",
            minimumDateAdded.toString()
        )

        val sortOrder =
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"

        val results = mutableListOf<MediaRow>()

        resolver.query(
            filesUri,
            projection.toTypedArray(),
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->

            val idIndex =
                cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns._ID
                )

            val nameIndex =
                cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.DISPLAY_NAME
                )

            val mimeTypeIndex =
                cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.MIME_TYPE
                )

            val pathIndex =
                cursor.getColumnIndexOrThrow(pathColumn)

            val dateAddedIndex =
                cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.DATE_ADDED
                )

            val dateModifiedIndex =
                cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.DATE_MODIFIED
                )

            val sizeIndex =
                cursor.getColumnIndexOrThrow(
                    MediaStore.MediaColumns.SIZE
                )

            val pendingIndex =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.IS_PENDING
                    )
                } else {
                    -1
                }

            var checkedRows = 0

            while (
                cursor.moveToNext() &&
                checkedRows < MAX_ROWS_TO_CHECK
            ) {
                checkedRows++

                val id = cursor.getLong(idIndex)

                val displayName =
                    cursor.getString(nameIndex)
                        ?: "whatsapp_media_$id"

                val mimeType =
                    cursor.getString(mimeTypeIndex)

                val path =
                    cursor.getString(pathIndex)

                val fullPath =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        path
                    } else {
                        null
                    }

                val relativePath =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        path
                    } else {
                        null
                    }

                val folderName = extractFolderName(
                    fullPath = fullPath,
                    relativePath = relativePath
                )

                val dateAdded =
                    cursor.getLong(dateAddedIndex)

                val dateModified =
                    cursor.getLong(dateModifiedIndex)

                val mediaStoreSize =
                    if (!cursor.isNull(sizeIndex)) {
                        cursor.getLong(sizeIndex)
                    } else {
                        0L
                    }

                val isPending =
                    pendingIndex >= 0 &&
                            !cursor.isNull(pendingIndex) &&
                            cursor.getInt(pendingIndex) == 1

                val physicalFile = resolvePhysicalFile(
                    fullPath = fullPath,
                    relativePath = relativePath,
                    displayName = displayName
                )

                val physicalSize =
                    if (
                        physicalFile != null &&
                        physicalFile.exists() &&
                        physicalFile.canRead()
                    ) {
                        physicalFile.length()
                    } else {
                        0L
                    }

                val effectiveSize =
                    maxOf(mediaStoreSize, physicalSize)

                if (!isAcceptedWhatsAppPath(path)) {
                    continue
                }

                if (isRejectedFile(displayName, path)) {
                    continue
                }

                /*
                 * Some WhatsApp Business builds leave MediaStore stale with
                 * IS_PENDING=1 and SIZE=NULL even after the physical file is
                 * complete. In that case, accept the readable physical file.
                 */
                if (isPending && physicalSize <= 0L) {
                    Log.d(
                        TAG,
                        "Ignored pending file without readable fallback: " +
                                displayName
                    )
                    continue
                }

                if (effectiveSize <= 0L) {
                    Log.d(
                        TAG,
                        "Ignored empty file: $displayName"
                    )
                    continue
                }

                if (isPending && physicalSize > 0L) {
                    Log.d(
                        TAG,
                        "Using physical-file fallback for stale pending row: " +
                                "name=$displayName, size=$physicalSize, " +
                                "path=${physicalFile?.absolutePath}"
                    )
                }

                val mediaKind = detectMediaKind(
                    mimeType = mimeType,
                    path = path,
                    folderName = folderName,
                    displayName = displayName
                ) ?: continue

                val contentUri =
                    ContentUris.withAppendedId(
                        filesUri,
                        id
                    )

                results.add(
                    MediaRow(
                        id = id,
                        contentUri = contentUri,
                        displayName = displayName,
                        mimeType = mimeType,
                        sourcePath = path,
                        directFilePath = physicalFile
                            ?.takeIf { physicalSize > 0L }
                            ?.absolutePath,
                        folderName = folderName,
                        dateAddedSeconds = dateAdded,
                        dateModifiedSeconds = dateModified,
                        sizeBytes = effectiveSize,
                        kind = mediaKind
                    )
                )
            }
        }

        return results
    }

    /**
     * Process one MediaStore file and copy it to private app storage.
     */
    private suspend fun processMediaRow(row: MediaRow) {
        val key = row.uniqueKey

        if (processedFiles.containsKey(key)) {
            return
        }

        /*
         * Prevent two ContentObserver callbacks from processing
         * the same file simultaneously.
         */
        if (!filesBeingProcessed.add(key)) {
            return
        }

        try {
            val copiedMedia =
                copyToAppStorageWithRetry(row)
                    ?: return

            processedFiles[key] =
                System.currentTimeMillis()

            Log.d(
                TAG,
                "📦 WhatsApp media copied: " +
                        "name=${copiedMedia.displayName}, " +
                        "kind=${copiedMedia.kind}, " +
                        "folder=${row.folderName}, " +
                        "path=${copiedMedia.localPath}"
            )

            onMediaDetected(copiedMedia)

        } finally {
            filesBeingProcessed.remove(key)
        }
    }

    /**
     * Retry because MediaStore can send a callback while WhatsApp
     * is still finishing the file.
     */
    private suspend fun copyToAppStorageWithRetry(
        row: MediaRow
    ): BackedUpMedia? {

        repeat(COPY_ATTEMPTS) { attemptIndex ->
            val attempt = attemptIndex + 1

            try {
                val result = copyToAppStorage(row)

                if (result != null) {
                    return result
                }

            } catch (securityException: SecurityException) {
                throw securityException

            } catch (exception: Exception) {
                Log.e(
                    TAG,
                    "Copy attempt $attempt failed for " +
                            "${row.displayName}",
                    exception
                )
            }

            if (attempt < COPY_ATTEMPTS) {
                delay(COPY_RETRY_DELAY_MS)
            }
        }

        Log.e(
            TAG,
            "❌ Could not copy media after " +
                    "$COPY_ATTEMPTS attempts: ${row.displayName}"
        )

        return null
    }

    /**
     * Copy a WhatsApp media file from MediaStore into:
     *
     * getExternalFilesDir(null)/RecoveredMedia/image
     * getExternalFilesDir(null)/RecoveredMedia/video
     * getExternalFilesDir(null)/RecoveredMedia/voice
     * getExternalFilesDir(null)/RecoveredMedia/gif
     */
    private fun copyToAppStorage(
        row: MediaRow
    ): BackedUpMedia? {
        /*
        val destinationDirectory = File(
            context.getExternalFilesDir(null),
            "RecoveredMedia/" +
                    row.kind.name.lowercase(Locale.ROOT)
        )

        if (
            !destinationDirectory.exists() &&
            !destinationDirectory.mkdirs()
        ) {
            Log.e(
                TAG,
                "Could not create destination folder: " +
                        destinationDirectory.absolutePath
            )
            return null
        }
        */
        val isOutgoing =
            isOutgoingPath(row.sourcePath) ||
                    isOutgoingPath(row.directFilePath)

        val directionFolder =
            if (isOutgoing) {
                "sent"
            } else {
                "incoming"
            }

        val mediaTypeFolder =
            row.kind.name.lowercase(Locale.ROOT)

        val destinationDirectory = File(
            context.getExternalFilesDir(null),
            "RecoveredMedia/$directionFolder/$mediaTypeFolder"
        )
        val safeFileName =
            sanitizeFileName(row.displayName)

        val destinationFile =
            createUniqueDestinationFile(
                directory = destinationDirectory,
                fileName = safeFileName
            )

        val parentDirectory = destinationFile.parentFile

        if (
            parentDirectory == null ||
            (
                    !parentDirectory.exists() &&
                            !parentDirectory.mkdirs()
                    )
        ) {
            Log.e(
                TAG,
                "Could not create parent folder before copy: " +
                        destinationFile.absolutePath
            )
            return null
        }

        val sourceFile =
            row.directFilePath
                ?.let(::File)
                ?.takeIf {
                    it.exists() &&
                            it.canRead() &&
                            it.length() > 0L
                }

        val sourceLengthBefore =
            sourceFile?.length() ?: row.sizeBytes

        val inputStream =
            if (sourceFile != null) {
                Log.d(
                    TAG,
                    "Copying through direct file fallback: " +
                            sourceFile.absolutePath
                )
                sourceFile.inputStream()
            } else {
                resolver.openInputStream(row.contentUri)
                    ?: return null
            }

        try {
            inputStream.use { input ->
                destinationFile.outputStream().use { output ->
                    input.copyTo(output)
                    output.flush()
                }
            }

            if (!destinationFile.exists()) {
                return null
            }

            if (destinationFile.length() <= 0L) {
                destinationFile.delete()
                return null
            }

            val sourceLengthAfter = sourceFile?.length()

            /*
             * For a direct-file fallback, require the source size to remain
             * stable throughout the copy. This prevents backing up a file
             * while WhatsApp is still writing it.
             */
            if (
                sourceFile != null &&
                (
                        sourceLengthAfter == null ||
                                sourceLengthAfter <= 0L ||
                                sourceLengthAfter != sourceLengthBefore ||
                                destinationFile.length() != sourceLengthAfter
                        )
            ) {
                Log.e(
                    TAG,
                    "Direct source changed during copy: " +
                            "before=$sourceLengthBefore, " +
                            "after=$sourceLengthAfter, " +
                            "copied=${destinationFile.length()}"
                )

                destinationFile.delete()
                return null
            }

            /*
             * If MediaStore knows the original size, make sure the copied
             * file is not smaller because of an incomplete write.
             */
            if (
                sourceFile == null &&
                row.sizeBytes > 0L &&
                destinationFile.length() < row.sizeBytes
            ) {
                Log.e(
                    TAG,
                    "Incomplete copy: expected=${row.sizeBytes}, " +
                            "actual=${destinationFile.length()}"
                )

                destinationFile.delete()
                return null
            }

         //   val isOutgoing = isOutgoingPath(row.sourcePath)

            return BackedUpMedia(
                key = row.uniqueKey,
                kind = row.kind,
                localPath = destinationFile.absolutePath,
                originalUri = row.contentUri.toString(),
                displayName = row.displayName,
                relativePath = row.sourcePath,
                detectedAt = System.currentTimeMillis(),
                isOutgoing = isOutgoing
            )

        } catch (exception: Exception) {
            if (destinationFile.exists()) {
                destinationFile.delete()
            }

            throw exception
        }
    }

    /**
     * Extract the first folder directly below WhatsApp's Media directory.
     *
     * Examples:
     * .../Media/WhatsApp Voice Notes/202625/ -> WhatsApp Voice Notes
     * .../Media/WhatsApp Business Images/  -> WhatsApp Business Images
     */
    private fun extractFolderName(
        fullPath: String?,
        relativePath: String?
    ): String {
        val path = relativePath
            ?.takeIf { it.isNotBlank() }
            ?: fullPath?.takeIf { it.isNotBlank() }
            ?: return "Unknown"

        val folders = path
            .replace("\\", "/")
            .split('/')
            .filter { it.isNotBlank() }

        val mediaIndex = folders.indexOfLast {
            it.equals("Media", ignoreCase = true)
        }

        if (mediaIndex >= 0 && mediaIndex + 1 < folders.size) {
            return folders[mediaIndex + 1]
        }

        return folders.lastOrNull() ?: "Unknown"
    }


    /**
     * Resolve the real shared-storage file represented by MediaStore.
     *
     * Android 10+ normally gives a directory in RELATIVE_PATH. Older
     * Android versions normally give the complete file path in DATA.
     */
    private fun resolvePhysicalFile(
        fullPath: String?,
        relativePath: String?,
        displayName: String
    ): File? {
        if (!fullPath.isNullOrBlank()) {
            val fullPathFile = File(fullPath)

            return if (
                fullPathFile.name.equals(
                    displayName,
                    ignoreCase = true
                )
            ) {
                fullPathFile
            } else {
                File(fullPathFile, displayName)
            }
        }

        if (!relativePath.isNullOrBlank()) {
            val relativeDirectory = File(
                Environment.getExternalStorageDirectory(),
                relativePath
                    .replace("\\", "/")
                    .trimStart('/')
            )

            return File(relativeDirectory, displayName)
        }

        return null
    }

    private fun isAcceptedWhatsAppPath(
        path: String?
    ): Boolean {
        if (path.isNullOrBlank()) {
            return false
        }

        val normalized =
            path.replace("\\", "/")

        return normalized.contains(
            "Android/media/com.whatsapp/WhatsApp/Media/",
            ignoreCase = true
        ) || normalized.contains(
            "Android/media/com.whatsapp.w4b/" +
                    "WhatsApp Business/Media/",
            ignoreCase = true
        ) || normalized.contains(
            "/WhatsApp/Media/",
            ignoreCase = true
        ) || normalized.contains(
            "/WhatsApp Business/Media/",
            ignoreCase = true
        )
    }

    /**
     * Reject temporary, hidden and thumbnail files.
     * Sent files are accepted so that outgoing voice/video can be captured.
     */
    private fun isRejectedFile(
        displayName: String,
        path: String?
    ): Boolean {
        val normalizedName =
            displayName.lowercase(Locale.ROOT)

        val normalizedPath =
            path
                ?.replace("\\", "/")
                ?.lowercase(Locale.ROOT)
                .orEmpty()

        return normalizedName.endsWith(".tmp") ||
                normalizedName.endsWith(".temp") ||
                normalizedName.endsWith(".nomedia") ||
                normalizedName.startsWith(".") ||
                normalizedPath.contains("/private/") ||
                normalizedPath.contains("/thumbnails/")
    }

    /*
    private fun isOutgoingPath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val normalized = path.replace("\\", "/").lowercase(Locale.ROOT)
        return normalized.contains("/sent/")
    }
    */
    private fun isOutgoingPath(
        path: String?
    ): Boolean {
        if (path.isNullOrBlank()) return false

        val normalizedPath =
            path.replace("\\", "/")

        return normalizedPath.contains(
            "/Sent/",
            ignoreCase = true
        ) ||
                normalizedPath.endsWith(
                    "/Sent",
                    ignoreCase = true
                )
    }
    /**
     * Determine whether the file is an image, video, voice note or GIF.
     */
    private fun detectMediaKind(
        mimeType: String?,
        path: String?,
        folderName: String?,
        displayName: String
    ): MediaKind? {

        val combinedText = buildString {
            append(mimeType.orEmpty())
            append(' ')
            append(path.orEmpty())
            append(' ')
            append(folderName.orEmpty())
            append(' ')
            append(displayName)
        }.lowercase(Locale.ROOT)

        return when {
            /*
             * WhatsApp animated GIFs may be stored as MP4,
             * so check the folder name before checking video MIME.
             */
            combinedText.contains("animated gifs") ||
                    combinedText.contains("animated gif") ||
                    mimeType.equals(
                        "image/gif",
                        ignoreCase = true
                    ) -> {
                MediaKind.GIF
            }

            combinedText.contains("voice notes") ||
                    combinedText.contains("voice note") ||
                    combinedText.contains("ptt-") -> {
                MediaKind.VOICE
            }

            mimeType
                ?.startsWith(
                    "audio/",
                    ignoreCase = true
                ) == true -> {
                MediaKind.VOICE
            }

            mimeType
                ?.startsWith(
                    "video/",
                    ignoreCase = true
                ) == true ||
                    combinedText.contains("whatsapp video") ||
                    combinedText.contains(
                        "whatsapp business video"
                    ) -> {
                MediaKind.VIDEO
            }

            mimeType
                ?.startsWith(
                    "image/",
                    ignoreCase = true
                ) == true ||
                    combinedText.contains("whatsapp images") ||
                    combinedText.contains(
                        "whatsapp business images"
                    ) ||
                    combinedText.contains("stickers") -> {
                MediaKind.IMAGE
            }

            else -> null
        }
    }

    private fun sanitizeFileName(
        originalName: String
    ): String {
        val safeName = originalName
            .replace(
                Regex("""[\\/:*?"<>|]"""),
                "_"
            )
            .trim()

        return if (safeName.isBlank()) {
            "whatsapp_media_${System.currentTimeMillis()}"
        } else {
            safeName
        }
    }

    /**
     * Avoid replacing a previously backed-up file with the same name.
     */
    private fun createUniqueDestinationFile(
        directory: File,
        fileName: String
    ): File {
        val initialFile =
            File(directory, fileName)

        if (!initialFile.exists()) {
            return initialFile
        }

        val extensionIndex =
            fileName.lastIndexOf('.')

        val baseName =
            if (extensionIndex > 0) {
                fileName.substring(
                    0,
                    extensionIndex
                )
            } else {
                fileName
            }

        val extension =
            if (
                extensionIndex > 0 &&
                extensionIndex < fileName.lastIndex
            ) {
                fileName.substring(extensionIndex)
            } else {
                ""
            }

        return File(
            directory,
            "${baseName}_${System.currentTimeMillis()}$extension"
        )
    }

    /**
     * Prevent processedFiles from growing forever.
     */
    private fun cleanProcessedCache() {
        val currentTime =
            System.currentTimeMillis()

        val iterator =
            processedFiles.entries.iterator()

        while (iterator.hasNext()) {
            val entry = iterator.next()

            if (
                currentTime - entry.value >
                PROCESSED_CACHE_LIFETIME_MS
            ) {
                iterator.remove()
            }
        }
    }

    private fun handleChangedMediaUri(
        changedUri: Uri
    ) {
        val uriKey = changedUri.toString()

        if (!activeUriJobs.add(uriKey)) {
            Log.d(
                TAG,
                "URI is already being monitored: $changedUri"
            )
            return
        }

        scope.launch(Dispatchers.IO) {
            try {
                cleanProcessedCache()

                var mediaHint = readMediaHint(changedUri)

                if (mediaHint != null) {
                    Log.d(
                        TAG,
                        "Media hint: " +
                                "name=${mediaHint.displayName}, " +
                                "path=${mediaHint.sourcePath}"
                    )
                }

                /*
                 * Ignore files that are clearly unrelated to WhatsApp.
                 *
                 * WhatsApp .Shared files must not be rejected here because
                 * WhatsApp may later replace the same URI with the final
                 * voice, image, or video file.
                 */
                if (
                    mediaHint != null &&
                    shouldIgnoreMediaHint(mediaHint)
                ) {
                    Log.d(
                        TAG,
                        "Ignoring unrelated MediaStore URI: " +
                                "name=${mediaHint.displayName}, " +
                                "path=${mediaHint.sourcePath}"
                    )
                    return@launch
                }

                val startedAsWhatsAppTemporary =
                    isWhatsAppTemporaryPath(
                        mediaHint?.sourcePath
                    )

                /*
                 * Temporary .Shared rows normally disappear or become the final
                 * WhatsApp file within several seconds. They do not need a full
                 * 60-second polling job.
                 */
                val maximumAttempts =
                    if (startedAsWhatsAppTemporary) {
                        15
                    } else {
                        60
                    }

                var missingRowAttempts = 0

                repeat(maximumAttempts) { attemptIndex ->
                    val attempt = attemptIndex + 1

                    /*
                     * Refresh the hint because WhatsApp can change the same
                     * MediaStore URI from:
                     *
                     * .Shared/random.enc.tmp
                     *
                     * into:
                     *
                     * Media/WhatsApp Business Voice Notes/.../PTT-....opus
                     */
                    val refreshedHint =
                        readMediaHint(changedUri)

                    if (refreshedHint != null) {
                        mediaHint = refreshedHint

                        if (shouldIgnoreMediaHint(refreshedHint)) {
                            Log.d(
                                TAG,
                                "URI changed to an unrelated file; " +
                                        "stopping monitoring: " +
                                        "name=${refreshedHint.displayName}, " +
                                        "path=${refreshedHint.sourcePath}"
                            )
                            return@launch
                        }
                    }

                    val exactRow =
                        queryChangedMediaUri(changedUri)

                    if (exactRow != null) {
                        Log.d(
                            TAG,
                            "✅ Media ready after attempt $attempt: " +
                                    exactRow.displayName
                        )

                        processMediaRow(exactRow)
                        return@launch
                    }

                    /*
                     * Only search by name and path when the hint already points
                     * to the final WhatsApp Media folder.
                     *
                     * Do not search using a .Shared temporary filename because
                     * its encrypted temporary name differs from the final file.
                     */
                    val finalWhatsAppHint =
                        mediaHint?.takeIf { hint ->
                            isAcceptedWhatsAppPath(
                                hint.sourcePath
                            )
                        }

                    val fallbackRow =
                        if (finalWhatsAppHint != null) {
                            queryRecentWhatsAppMedia()
                                .firstOrNull { candidate ->

                                    val sameName =
                                        candidate.displayName.equals(
                                            finalWhatsAppHint.displayName,
                                            ignoreCase = true
                                        )

                                    val samePath =
                                        finalWhatsAppHint.sourcePath
                                            .isNullOrBlank() ||
                                                candidate.sourcePath.equals(
                                                    finalWhatsAppHint.sourcePath,
                                                    ignoreCase = true
                                                )

                                    sameName && samePath
                                }
                        } else {
                            null
                        }

                    if (fallbackRow != null) {
                        Log.d(
                            TAG,
                            "✅ Final WhatsApp file found by fallback scan " +
                                    "after attempt $attempt: " +
                                    fallbackRow.displayName
                        )

                        processMediaRow(fallbackRow)
                        return@launch
                    }

                    if (refreshedHint == null) {
                        missingRowAttempts++
                    } else {
                        missingRowAttempts = 0
                    }

                    /*
                     * WhatsApp sometimes deletes one of the temporary .Shared
                     * MediaStore rows. Another callback normally detects the
                     * final file, so do not keep polling the deleted URI.
                     */
                    if (
                        startedAsWhatsAppTemporary &&
                        missingRowAttempts >= 5
                    ) {
                        Log.d(
                            TAG,
                            "Temporary WhatsApp URI disappeared; " +
                                    "stopping this polling job: $changedUri"
                        )
                        return@launch
                    }

                    Log.d(
                        TAG,
                        "⏳ WhatsApp media not ready: " +
                                "attempt=$attempt/$maximumAttempts, " +
                                "uri=$changedUri"
                    )

                    if (attempt < maximumAttempts) {
                        delay(1_000L)
                    }
                }

                Log.w(
                    TAG,
                    "WhatsApp media did not become readable: " +
                            "${mediaHint?.displayName ?: changedUri}"
                )

            } catch (exception: SecurityException) {
                Log.e(
                    TAG,
                    "Permission denied for URI or direct file: $changedUri",
                    exception
                )

            } catch (exception: Exception) {
                Log.e(
                    TAG,
                    "Error processing URI: $changedUri",
                    exception
                )

            } finally {
                activeUriJobs.remove(uriKey)
            }
        }
    }

    private fun shouldIgnoreMediaHint(
        mediaHint: MediaHint
    ): Boolean {
        val path = mediaHint.sourcePath

        if (path.isNullOrBlank()) {
            return false
        }

        return !isAcceptedWhatsAppPath(path) &&
                !isWhatsAppTemporaryPath(path)
    }

    private fun isWhatsAppTemporaryPath(
        path: String?
    ): Boolean {
        if (path.isNullOrBlank()) {
            return false
        }

        val normalizedPath =
            path.replace("\\", "/")

        return normalizedPath.contains(
            "/WhatsApp Business/.Shared/",
            ignoreCase = true
        ) || normalizedPath.contains(
            "/WhatsApp/.Shared/",
            ignoreCase = true
        )
    }

    @Suppress("DEPRECATION")
    private fun queryChangedMediaUri(
        changedUri: Uri
    ): MediaRow? {

        val pathColumn =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.MediaColumns.RELATIVE_PATH
            } else {
                MediaStore.MediaColumns.DATA
            }

        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            pathColumn,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection.add(MediaStore.MediaColumns.IS_PENDING)
        }

        return try {
            resolver.query(
                changedUri,
                projection.toTypedArray(),
                null,
                null,
                null
            )?.use { cursor ->

                if (!cursor.moveToFirst()) {
                    Log.d(
                        TAG,
                        "No MediaStore row found for URI: $changedUri"
                    )
                    return@use null
                }

                val idIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns._ID
                    )

                val nameIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.DISPLAY_NAME
                    )

                val mimeIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.MIME_TYPE
                    )

                val pathIndex =
                    cursor.getColumnIndex(pathColumn)

                val dateAddedIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.DATE_ADDED
                    )

                val dateModifiedIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.DATE_MODIFIED
                    )

                val sizeIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.SIZE
                    )

                val pendingIndex =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cursor.getColumnIndex(
                            MediaStore.MediaColumns.IS_PENDING
                        )
                    } else {
                        -1
                    }

                val id =
                    if (idIndex >= 0 && !cursor.isNull(idIndex)) {
                        cursor.getLong(idIndex)
                    } else {
                        changedUri.lastPathSegment?.toLongOrNull() ?: 0L
                    }

                val displayName =
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        cursor.getString(nameIndex)
                    } else {
                        "whatsapp_media_$id"
                    }

                val mimeType =
                    if (mimeIndex >= 0 && !cursor.isNull(mimeIndex)) {
                        cursor.getString(mimeIndex)
                    } else {
                        null
                    }

                val sourcePath =
                    if (pathIndex >= 0 && !cursor.isNull(pathIndex)) {
                        cursor.getString(pathIndex)
                    } else {
                        null
                    }

                val fullPath =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        sourcePath
                    } else {
                        null
                    }

                val relativePath =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        sourcePath
                    } else {
                        null
                    }

                val folderName = extractFolderName(
                    fullPath = fullPath,
                    relativePath = relativePath
                )

                val dateAdded =
                    if (
                        dateAddedIndex >= 0 &&
                        !cursor.isNull(dateAddedIndex)
                    ) {
                        cursor.getLong(dateAddedIndex)
                    } else {
                        0L
                    }

                val dateModified =
                    if (
                        dateModifiedIndex >= 0 &&
                        !cursor.isNull(dateModifiedIndex)
                    ) {
                        cursor.getLong(dateModifiedIndex)
                    } else {
                        0L
                    }

                val mediaStoreSize =
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        cursor.getLong(sizeIndex)
                    } else {
                        0L
                    }

                val isPending =
                    pendingIndex >= 0 &&
                            !cursor.isNull(pendingIndex) &&
                            cursor.getInt(pendingIndex) == 1

                val physicalFile = resolvePhysicalFile(
                    fullPath = fullPath,
                    relativePath = relativePath,
                    displayName = displayName
                )

                val physicalExists =
                    physicalFile?.exists() == true

                val physicalReadable =
                    physicalFile?.canRead() == true

                val physicalSize =
                    if (physicalExists && physicalReadable) {
                        physicalFile?.length() ?: 0L
                    } else {
                        0L
                    }

                val effectiveSize =
                    maxOf(mediaStoreSize, physicalSize)

                Log.d(
                    TAG,
                    "MEDIA ROW: " +
                            "name=$displayName, " +
                            "mime=$mimeType, " +
                            "path=$sourcePath, " +
                            "folder=$folderName, " +
                            "mediaStoreSize=$mediaStoreSize, " +
                            "physicalSize=$physicalSize, " +
                            "physicalReadable=$physicalReadable, " +
                            "pending=$isPending, " +
                            "uri=$changedUri"
                )

                if (!isAcceptedWhatsAppPath(sourcePath)) {
                    Log.d(
                        TAG,
                        "Rejected non-WhatsApp path: $sourcePath"
                    )
                    return@use null
                }

                if (
                    isRejectedFile(
                        displayName = displayName,
                        path = sourcePath
                    )
                ) {
                    Log.d(
                        TAG,
                        "Rejected temporary or sent file: $displayName"
                    )
                    return@use null
                }

                if (isPending && physicalSize <= 0L) {
                    Log.d(
                        TAG,
                        "MediaStore is pending and no readable physical file " +
                                "is available: $displayName"
                    )
                    return@use null
                }

                if (effectiveSize <= 0L) {
                    Log.d(
                        TAG,
                        "Media file is not ready or has zero size: $displayName"
                    )
                    return@use null
                }

                if (isPending && physicalSize > 0L) {
                    Log.d(
                        TAG,
                        "✅ Stale MediaStore row bypassed with physical file: " +
                                "name=$displayName, size=$physicalSize, " +
                                "path=${physicalFile?.absolutePath}"
                    )
                }

                val mediaKind =
                    detectMediaKind(
                        mimeType = mimeType,
                        path = sourcePath,
                        folderName = folderName,
                        displayName = displayName
                    )

                if (mediaKind == null) {
                    Log.d(
                        TAG,
                        "Unable to determine media type: " +
                                "name=$displayName, mime=$mimeType"
                    )
                    return@use null
                }

                MediaRow(
                    id = id,
                    contentUri = changedUri,
                    displayName = displayName,
                    mimeType = mimeType,
                    sourcePath = sourcePath,
                    directFilePath = physicalFile
                        ?.takeIf { physicalSize > 0L }
                        ?.absolutePath,
                    folderName = folderName,
                    dateAddedSeconds = dateAdded,
                    dateModifiedSeconds = dateModified,
                    sizeBytes = effectiveSize,
                    kind = mediaKind
                )
            }

        } catch (securityException: SecurityException) {
            Log.e(
                TAG,
                "Permission denied while reading URI: $changedUri",
                securityException
            )
            null

        } catch (exception: Exception) {
            Log.e(
                TAG,
                "Failed to query changed URI: $changedUri",
                exception
            )
            null
        }
    }
    /**
     * Process a file directly (e.g. from FileObserver).
     */
    fun handleDirectFile(file: File) {
        scope.launch(Dispatchers.IO) {
            val path = file.absolutePath
            val folderName = extractFolderName(path, null)
            val kind = detectMediaKind(null, path, folderName, file.name)
                ?: return@launch

            val row = MediaRow(
                id = -1,
                contentUri = Uri.fromFile(file),
                displayName = file.name,
                mimeType = null,
                sourcePath = path,
                directFilePath = path,
                folderName = folderName,
                dateAddedSeconds = file.lastModified() / 1000,
                dateModifiedSeconds = file.lastModified() / 1000,
                sizeBytes = file.length(),
                kind = kind
            )

            processMediaRow(row)
        }
    }

    private data class MediaRow(
        val id: Long,
        val contentUri: Uri,
        val displayName: String,
        val mimeType: String?,
        val sourcePath: String?,
        val directFilePath: String?,
        val folderName: String,
        val dateAddedSeconds: Long,
        val dateModifiedSeconds: Long,
        val sizeBytes: Long,
        val kind: MediaKind
    ) {
        val uniqueKey: String
            get() {
                val sourceIdentity =
                    if (sourcePath.isNullOrBlank()) {
                        contentUri.toString()
                    } else {
                        sourcePath.trimEnd('/', '\\') + "/" + displayName
                    }

                return buildString {
                    append(sourceIdentity.lowercase(Locale.ROOT))
                    append(':')
                    append(sizeBytes)
                    append(':')
                    append(dateModifiedSeconds)
                }
            }
    }
    private data class MediaHint(
        val displayName: String,
        val sourcePath: String?
    )

    @Suppress("DEPRECATION")
    private fun readMediaHint(
        changedUri: Uri
    ): MediaHint? {

        val pathColumn =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.MediaColumns.RELATIVE_PATH
            } else {
                MediaStore.MediaColumns.DATA
            }

        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            pathColumn
        )

        return try {
            resolver.query(
                changedUri,
                projection,
                null,
                null,
                null
            )?.use { cursor ->

                if (!cursor.moveToFirst()) {
                    return@use null
                }

                val nameIndex =
                    cursor.getColumnIndex(
                        MediaStore.MediaColumns.DISPLAY_NAME
                    )

                val pathIndex =
                    cursor.getColumnIndex(pathColumn)

                val displayName =
                    if (
                        nameIndex >= 0 &&
                        !cursor.isNull(nameIndex)
                    ) {
                        cursor.getString(nameIndex)
                    } else {
                        null
                    }

                val sourcePath =
                    if (
                        pathIndex >= 0 &&
                        !cursor.isNull(pathIndex)
                    ) {
                        cursor.getString(pathIndex)
                    } else {
                        null
                    }

                if (displayName.isNullOrBlank()) {
                    null
                } else {
                    MediaHint(
                        displayName = displayName,
                        sourcePath = sourcePath
                    )
                }
            }

        } catch (exception: Exception) {
            Log.e(
                TAG,
                "Could not read MediaStore hint: $changedUri",
                exception
            )

            null
        }
    }


}