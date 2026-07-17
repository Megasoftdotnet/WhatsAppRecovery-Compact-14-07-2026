package com.example.whatsapprecovery

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.R
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/*
 * ============================================================
 * Source file before compacting: NotificationService.kt
 * ============================================================
 */

class NotificationService : NotificationListenerService() {

    companion object {
        private const val TAG = "BugTracker"

        /*
         * Blocks repeated updates of the same WhatsApp notification without
         * blocking a genuinely new message for too long.
         */
        private const val DEDUPLICATION_WINDOW_MS = 4_000L
        private const val DEDUPLICATION_CACHE_AGE_MS = 30 * 60 * 1000L

        private const val MEDIA_MATCH_TIMEOUT_MS = 60_000L
        private const val GIF_MATCH_TIMEOUT_MS = 60_000L

        /*
         * notification.when is used only when it is reasonably close to the
         * actual StatusBarNotification posting time.
         */
        private const val MAX_NOTIFICATION_TIME_DRIFT_MS = 2 * 60 * 1000L
    }

    private val supportedPackages = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b"
    )

    private val serviceScope = CoroutineScope(
        Dispatchers.IO + SupervisorJob()
    )

    private val mediaCorrelationEngine = MediaCorrelationEngine()

    private lateinit var mediaObserver: WhatsAppMediaStoreObserver

    /*
     * Key: notification key + package + sender + notification text
     * Value: the local time at which that notification was processed
     */
    private val recentNotifications = LinkedHashMap<String, Long>()

    private val database by lazy {
        AppDatabase.getDatabase(applicationContext)
    }

    private val fileObservers = mutableListOf<WhatsAppMediaObserver>()

    override fun onCreate() {
        super.onCreate()
        startForegroundService()
        Log.d(TAG, "NotificationService created â€” sender-safe correlation enabled")

        mediaObserver = WhatsAppMediaStoreObserver(
            context = applicationContext,
            scope = serviceScope
        ) { detectedMedia ->
            // ... (existing callback logic)
            Log.d(
                TAG,
                "âž¡ï¸ first_oncreate_name_type: " +
                        "name=${detectedMedia.displayName}, " +
                        "type=${detectedMedia.kind}, " +
                        "path=${detectedMedia.localPath}, " +
                        "outgoing=${detectedMedia.isOutgoing}"
            )

            try {
                if (detectedMedia.isOutgoing) {
                    handleOutgoingMedia(detectedMedia)
                } else {
                    Log.d(
                        TAG,
                        "âž¡ï¸ Calling mediaCorrelationEngine.addMedia()"
                    )
                    mediaCorrelationEngine.addMedia(detectedMedia)
                }

                Log.d(
                    TAG,
                    "âœ… mediaCorrelationEngine.addMedia() completed"
                )

            } catch (exception: CancellationException) {
                throw exception

            } catch (exception: Exception) {
                Log.e(
                    TAG,
                    "âŒ mediaCorrelationEngine.addMedia() failed for " +
                            detectedMedia.displayName,
                    exception
                )
            }
        }

        mediaObserver.register()
        startFileObservers()
    }

    private fun startForegroundService() {
        val channelId = "recovery_service_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = android.app.NotificationChannel(
                channelId,
                "WhatsApp Recovery Service",
                android.app.NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(android.app.NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            android.app.Notification.Builder(this, channelId)
                .setContentTitle("WhatsApp Recovery Active")
                .setContentText("Monitoring for deleted messages...")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .build()
        } else {
            android.app.Notification.Builder(this)
                .setContentTitle("WhatsApp Recovery Active")
                .setContentText("Monitoring for deleted messages...")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .build()
        }

        startForeground(1, notification)
    }

    private fun startFileObservers() {
        val storage = Environment.getExternalStorageDirectory().absolutePath
        val folders = listOf(
            // WhatsApp Stickers
            "$storage/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers" to "Stickers",
            "$storage/WhatsApp/Media/WhatsApp Stickers" to "Stickers",
            // WhatsApp Business Stickers
            "$storage/Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Stickers" to "Stickers",
            "$storage/WhatsApp Business/Media/WhatsApp Business Stickers" to "Stickers",
            // WhatsApp Voice Notes (Often have .nomedia)
            "$storage/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Voice Notes" to "Voice Notes",
            "$storage/WhatsApp/Media/WhatsApp Voice Notes" to "Voice Notes",
            // WhatsApp Business Voice Notes
            "$storage/Android/media/com.whatsapp.w4b/WhatsApp Business/Media/WhatsApp Business Voice Notes" to "Voice Notes",
            "$storage/WhatsApp Business/Media/WhatsApp Business Voice Notes" to "Voice Notes"
        )

        folders.forEach { (path, label) ->
            val folder = File(path)
            if (folder.exists()) {
                Log.d(TAG, "ðŸ“‚ Starting FileObserver for $label: $path")
                val observer = WhatsAppMediaObserver(path, label) { fullPath, _ ->
                    Log.d(TAG, "ðŸŽ¯ FileObserver detected file: $fullPath")
                    mediaObserver.handleDirectFile(File(fullPath))
                }
                observer.start()
                fileObservers.add(observer)
            }
        }
    }

    override fun onStartCommand(intent: android.content.Intent?, flags: Int, startId: Int): Int {
        Log.d(TAG, "NotificationService onStartCommand - action=${intent?.action}")
        
        if (intent?.action == "ACTION_SYNC_MEDIA") {
            catchUpOnActiveNotifications()
        }

        return START_STICKY
    }

    override fun onListenerConnected() {
        super.onListenerConnected()

        Log.d(TAG, "âœ… Notification listener connected")

        if (::mediaObserver.isInitialized) {
            mediaObserver.register()
        }

        // Catch up on active notifications that might have been missed
        catchUpOnActiveNotifications()
    }

    private fun catchUpOnActiveNotifications() {
        serviceScope.launch {
            try {
                val activeNotifications = getActiveNotifications()
                if (activeNotifications != null) {
                    Log.d(TAG, "Catching up on ${activeNotifications.size} active notifications")
                    for (sbn in activeNotifications) {
                        onNotificationPosted(sbn)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to catch up on active notifications", e)
            }
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.e(TAG, "âš ï¸ Notification listener disconnected. Attempting to request rebind...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            requestRebind(android.content.ComponentName(this, NotificationService::class.java))
        }
    }

    private fun resolveMessageDisplayTime(
        sbn: StatusBarNotification
    ): Long {

        val extras = sbn.notification.extras

        /*
         * WhatsApp usually stores the real message timestamp inside
         * Notification.MessagingStyle messages.
         *
         * This timestamp remains the original message time even when
         * WhatsApp or MIUI reposts an old active notification.
         */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val messageBundles =
                    extras.getParcelableArray(
                        Notification.EXTRA_MESSAGES
                    )

                if (messageBundles != null) {
                    val messages =
                        Notification.MessagingStyle.Message
                            .getMessagesFromBundleArray(
                                messageBundles
                            )

                    val latestMessageTime =
                        messages
                            .map { message ->
                                message.timestamp
                            }
                            .filter { timestamp ->
                                timestamp > 0L
                            }
                            .maxOrNull()

                    if (latestMessageTime != null) {
                        return latestMessageTime
                    }
                }

            } catch (exception: Exception) {
                Log.w(
                    TAG,
                    "Could not read MessagingStyle timestamp",
                    exception
                )
            }
        }

        /*
         * Secondary fallback.
         */
        val notificationWhen =
            sbn.notification.`when`

        if (notificationWhen > 0L) {
            return notificationWhen
        }

        /*
         * Last fallback only.
         */
        return sbn.postTime
            .takeIf { it > 0L }
            ?: System.currentTimeMillis()
    }

    override fun onNotificationPosted(
        sbn: StatusBarNotification
    ) {
        super.onNotificationPosted(sbn)

        val packageName = sbn.packageName

        if (packageName !in supportedPackages) {
            return
        }

        val isGroupSummary =
            (sbn.notification.flags and
                    Notification.FLAG_GROUP_SUMMARY) != 0

        if (isGroupSummary) {
            Log.d(
                TAG,
                "Ignored WhatsApp group-summary notification"
            )
            return
        }

        val extras = sbn.notification.extras

        /*
         * Extraction logic for Sender vs Group Name.
         * targetChatName is the ID for the conversation entry.
         * cleanMessage is the text stored in the database.
         */
        val rawTitle = firstNonBlank(
            extras.getCharSequence(Notification.EXTRA_TITLE_BIG),
            extras.getCharSequence(Notification.EXTRA_TITLE),
            extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
        )

        if (rawTitle.isNullOrBlank()) {
            Log.d(TAG, "Notification ignored: title is empty")
            return
        }

        val rawText = firstNonBlank(
            extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
            extras.getCharSequence(Notification.EXTRA_TEXT),
            extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
        )

        if (rawText.isNullOrBlank()) {
            Log.d(TAG, "Notification ignored: text is empty")
            return
        }

        var senderName: String
        var chatName: String
        var finalMessageText: String

        // WhatsApp group notifications often have title="Group Name" and text="Sender: Message"
        // or title="Sender: Group Name" depending on the version and Android build.
        if (rawTitle.contains(":")) {
            // Case: Title is "Sender: Group Name"
            chatName = WhatsAppChatNormalizer.normalize(rawTitle.substringAfter(":"))
            senderName = rawTitle.substringBefore(":").trim()
            finalMessageText = "[$senderName]: $rawText"
        } else if (rawText.contains(":")) {
            // Case: Title is "Group Name", Text is "Sender: Message"
            chatName = WhatsAppChatNormalizer.normalize(rawTitle)
            senderName = rawText.substringBefore(":").trim()
            val actualContent = rawText.substringAfter(":").trim()
            
            // Validate if it's really a sender name (usually short, no spaces or special chars unless it's a contact)
            if (senderName.length < 40) { 
                finalMessageText = "[$senderName]: $actualContent"
            } else {
                // False positive for a colon in the message
                chatName = WhatsAppChatNormalizer.normalize(rawTitle)
                senderName = chatName
                finalMessageText = rawText
            }
        } else {
            // Individual chat
            chatName = WhatsAppChatNormalizer.normalize(rawTitle)
            senderName = chatName
            finalMessageText = rawText
        }

        // Time used only to correlate the notification with the media file.
        val correlationTime =
            resolveNotificationTime(sbn)

        // Time used to order chats/messages in the UI.
        val displayTime =
            resolveMessageDisplayTime(sbn)

        if (
            isDuplicateNotification(
                notificationKey = sbn.key,
                packageName = packageName,
                senderName = chatName,
                messageText = finalMessageText,
                messageTime = displayTime
            )
        ) {
            Log.d(
                TAG,
                "â™»ï¸ Duplicate notification blocked: " +
                        "$chatName â€” $finalMessageText"
            )
            return
        }

        val mediaKind =
            detectMediaKindFromNotification(finalMessageText)

        VoiceAssistantNotifier.announceIncoming(
            context = applicationContext,
            chatName = chatName,
            messageText = finalMessageText,
            mediaKind = mediaKind
        )

        Log.d(
            TAG,
            "ðŸ“¨ WhatsApp notification received: " +
                    "package=$packageName, " +
                    "chat=$chatName, " +
                    "sender=$senderName, " +
                    "text=$finalMessageText, " +
                    "kind=${mediaKind ?: "TEXT"}"
        )

        val isViewOnce = finalMessageText.contains("view once", ignoreCase = true) || 
                         finalMessageText.contains("Ø¹Ø±Ø¶ Ù„Ù…Ø±Ø© ÙˆØ§Ø­Ø¯Ø©", ignoreCase = true)

        if (mediaKind == null) {
            saveTextMessage(
                senderName = chatName,
                messageText = finalMessageText,
                receivedAt = displayTime
            )
        } else {
            saveMediaMessage(
                senderName = chatName,
                messageText = finalMessageText,
                mediaKind = mediaKind,
                correlationTime = correlationTime,
                receivedAt = displayTime,
                notificationKey = sbn.key,
                isViewOnce = isViewOnce
            )
        }
    }

    /**
     * Handles media sent by the user (outgoing).
     * These don't have incoming notifications, so we use ActiveChatTracker.
     */
    private fun handleOutgoingMedia(media: BackedUpMedia) {
        val activeChat = ActiveChatTracker.currentChatName

        val senderName = if (!activeChat.isNullOrBlank()) {
            Log.d(TAG, "ðŸŽ¯ Outgoing media matched with active chat: $activeChat")
            activeChat
        } else {
            Log.w(TAG, "âš ï¸ Outgoing media detected but no active chat found. Using 'Sent Media'")
            "Sent Media"
        }

        val text = when (media.kind) {
            MediaKind.VOICE -> "Voice message (Sent)"
            MediaKind.VIDEO -> "Video (Sent)"
            MediaKind.IMAGE -> "Photo (Sent)"
            MediaKind.GIF -> "GIF (Sent)"
        }

        serviceScope.launch {
            val deletedMessage = DeletedMessage(
                senderName = senderName,
                messageText = text,
                timestamp = media.detectedAt,
                messageType = media.kind.name,
                mediaFilePath = media.localPath,
                isDeleted = false,
                isViewOnce = false
            )

            insertMessage(
                message = deletedMessage,
                successLog = "âœ… Outgoing ${media.kind.name} saved for $senderName"
            )
        }
    }

    /**
     * Removes MIUI/WhatsApp prefixes and WhatsApp message-count suffixes.
     * Delegated to WhatsAppChatNormalizer.
     */
    private fun normalizeWhatsAppChatTitle(
        rawTitle: String
    ): String {
        return WhatsAppChatNormalizer.normalize(rawTitle)
    }

    /**
     * Uses notification.when only when it is close to the actual post time.
     * Otherwise postTime is safer for media correlation.
     */
    private fun resolveNotificationTime(
        sbn: StatusBarNotification
    ): Long {
        val now = System.currentTimeMillis()

        val postTime =
            sbn.postTime.takeIf { it > 0L } ?: now

        val notificationWhen =
            sbn.notification.`when`

        return if (
            notificationWhen > 0L &&
            abs(notificationWhen - postTime) <=
            MAX_NOTIFICATION_TIME_DRIFT_MS
        ) {
            notificationWhen
        } else {
            postTime
        }
    }

    /**
     * Saves a normal WhatsApp text notification immediately.
     */
    private fun saveTextMessage(
        senderName: String,
        messageText: String,
        receivedAt: Long
    ) {
        val senderForSave = senderName
        val textForSave = messageText
        val timeForSave = receivedAt

        serviceScope.launch {
            val deletedMessage = DeletedMessage(
                senderName = senderForSave,
                messageText = textForSave,
                timestamp = timeForSave,
                messageType = "Text",
                mediaFilePath = null,
                isDeleted = false,
                isViewOnce = false
            )

            insertMessage(
                message = deletedMessage,
                successLog =
                    "âœ… Text message saved: sender=$senderForSave"
            )
        }
    }

    /**
     * Waits for WhatsAppMediaStoreObserver to copy the corresponding file.
     * All values are copied into local immutable variables before launching
     * the coroutine, so a later notification cannot replace the sender name.
     */
    private fun saveMediaMessage(
        senderName: String,
        messageText: String,
        mediaKind: MediaKind,
        correlationTime: Long,
        receivedAt: Long,
        notificationKey: String,
        isViewOnce: Boolean = false
    ) {
        val senderForMatch = senderName
        val textForMatch = messageText
        val kindForMatch = mediaKind
        val timeForMatch = correlationTime
        val baseDisplayTime = receivedAt
        val keyForMatch = notificationKey
        val viewOnceFlag = isViewOnce

        serviceScope.launch {
            Log.d(
                TAG,
                "ðŸ”Ž Waiting for ${kindForMatch.name} media: " +
                        "sender=$senderForMatch, " +
                        "notificationTime=$timeForMatch, " +
                        "key=$keyForMatch"
            )

            val timeout = when (kindForMatch) {
                MediaKind.GIF -> GIF_MATCH_TIMEOUT_MS
                else -> MEDIA_MATCH_TIMEOUT_MS
            }

            val matchedMedia =
                mediaCorrelationEngine.awaitMatch(
                    expectedKind = kindForMatch,
                    notificationTime = timeForMatch,
                    sender = senderForMatch,
                    timeoutMs = timeout
                )

            /*
             * Keep correlation time separate from UI ordering time.
             * A media notification may contain an older notification.when,
             * while the file is detected later. Using the latest real event
             * time keeps a newly arrived voice at the top of the chat list.
             */
            val timeForSave =
                if (matchedMedia != null) {
                    maxOf(
                        baseDisplayTime,
                        matchedMedia.detectedAt
                    )
                } else {
                    baseDisplayTime
                }

            val deletedMessage = DeletedMessage(
                senderName = senderForMatch,
                messageText = textForMatch,
                timestamp = timeForSave,
                messageType = kindForMatch.name,
                mediaFilePath = matchedMedia?.localPath,
                isDeleted = false,
                isViewOnce = viewOnceFlag
            )

            if (matchedMedia != null) {
                val differenceMs =
                    matchedMedia.detectedAt - timeForMatch

                Log.d(
                    TAG,
                    "âœ… ${kindForMatch.name} correlation completed: " +
                            "sender=$senderForMatch, " +
                            "file=${matchedMedia.displayName}, " +
                            "difference=${differenceMs}ms, " +
                            "savedTimestamp=$timeForSave"
                )

                insertMessage(
                    message = deletedMessage,
                    successLog =
                        "âœ… ${kindForMatch.name} matched and saved: " +
                                "sender=$senderForMatch, " +
                                "file=${matchedMedia.localPath}"
                )
            } else {
                insertMessage(
                    message = deletedMessage,
                    successLog =
                        "âš ï¸ ${kindForMatch.name} notification saved " +
                                "without matched media: " +
                                "sender=$senderForMatch"
                )
            }
        }
    }

    /**
     * Inserts a message into the Room database.
     */
    private suspend fun insertMessage(
        message: DeletedMessage,
        successLog: String
    ) {
        try {
            database.messageDao().insertMessage(message)
            Log.d(TAG, successLog)

        } catch (exception: CancellationException) {
            throw exception

        } catch (exception: Exception) {
            Log.e(
                TAG,
                "âŒ Database insertion failed: ${exception.message}",
                exception
            )
        }
    }

    /**
     * Determines the expected media type from WhatsApp notification text.
     */
    private fun detectMediaKindFromNotification(
        messageText: String
    ): MediaKind? {
        val text = messageText
            .trim()
            .lowercase(Locale.ROOT)

        return when {
            text.contains("gif") ||
                    text.contains("ØµÙˆØ±Ø© Ù…ØªØ­Ø±ÙƒØ©") -> {
                MediaKind.GIF
            }

            text.contains("voice message") ||
                    text.contains("voice note") ||
                    text.contains("audio") ||
                    text.contains("Ø±Ø³Ø§Ù„Ø© ØµÙˆØªÙŠØ©") ||
                    text.contains("Ù…Ù‚Ø·Ø¹ ØµÙˆØªÙŠ") ||
                    text.contains("ØµÙˆØªÙŠ") ||
                    text.contains("ðŸŽ¤") -> {
                MediaKind.VOICE
            }

            text.contains("video") ||
                    text.contains("ÙÙŠØ¯ÙŠÙˆ") ||
                    text.contains("ðŸŽ¥") -> {
                MediaKind.VIDEO
            }

            text.contains("photo") ||
                    text.contains("image") ||
                    text.contains("media") ||
                    text.contains("picture") ||
                    text.contains("sticker") ||
                    text.contains("view once") ||
                    text.contains("Ø¹Ø±Ø¶ Ù„Ù…Ø±Ø© ÙˆØ§Ø­Ø¯Ø©") ||
                    text.contains("ØµÙˆØ±Ø©") ||
                    text.contains("ÙˆØ³Ø§Ø¦Ø·") ||
                    text.contains("Ù…Ù„ØµÙ‚") ||
                    text.contains("ðŸ“·") ||
                    text.contains("ðŸ–¼") -> {
                MediaKind.IMAGE
            }

            else -> null
        }
    }

    /**
     * Blocks repeated updates for the same notification for a short period.
     */

    @Synchronized
    private fun isDuplicateNotification(
        notificationKey: String,
        packageName: String,
        senderName: String,
        messageText: String,
        messageTime: Long
    ): Boolean {

        val now =
            System.currentTimeMillis()

        removeOldDeduplicationEntries(now)

        val normalizedSender =
            normalizeText(senderName)

        val normalizedMessage =
            normalizeText(messageText)

        /*
         * The real message time distinguishes two genuine messages that have
         * the same generic text, such as two "Voice message" notifications.
         *
         * But an old reposted notification keeps the same message timestamp,
         * so it is blocked.
         */
        val fingerprint = buildString {
            append(notificationKey)
            append('|')
            append(packageName)
            append('|')
            append(normalizedSender)
            append('|')
            append(normalizedMessage)
            append('|')
            append(messageTime)
        }

        val previousTime =
            recentNotifications[fingerprint]

        if (previousTime != null) {
            return true
        }

        recentNotifications[fingerprint] = now

        return false
    }

    /**
     * Removes expired entries to prevent the map from growing forever.
     */
    private fun removeOldDeduplicationEntries(
        currentTime: Long
    ) {
        val iterator =
            recentNotifications.entries.iterator()

        while (iterator.hasNext()) {
            val entry = iterator.next()

            if (
                currentTime - entry.value >
                DEDUPLICATION_CACHE_AGE_MS
            ) {
                iterator.remove()
            }
        }
    }

    private fun normalizeText(
        value: String
    ): String {
        return value
            .trim()
            .replace(Regex("\\s+"), " ")
            .lowercase(Locale.ROOT)
    }

    /**
     * Returns the first non-null and non-empty CharSequence.
     */
    private fun firstNonBlank(
        vararg values: CharSequence?
    ): String? {
        for (value in values) {
            val text = value
                ?.toString()
                ?.trim()

            if (!text.isNullOrBlank()) {
                return text
            }
        }

        return null
    }

    override fun onDestroy() {
        Log.d(TAG, "NotificationService destroyed")

        if (::mediaObserver.isInitialized) {
            mediaObserver.unregister()
        }

        fileObservers.forEach { it.stop() }
        fileObservers.clear()

        serviceScope.cancel()

        super.onDestroy()
    }
}

/*
 * ============================================================
 * Source file before compacting: WhatsAppMediaStoreObserver.kt
 * ============================================================
 */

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
                "âœ… WhatsApp MediaStore observer registered"
            )

        } catch (exception: Exception) {
            Log.e(
                TAG,
                "âŒ Could not register MediaStore observer",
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
                    "âŒ Media permission denied. " +
                            "Check READ_MEDIA permissions.",
                    securityException
                )

            } catch (exception: Exception) {
                Log.e(
                    TAG,
                    "âŒ MediaStore processing error",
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
                "ðŸ“¦ WhatsApp media copied: " +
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
            "âŒ Could not copy media after " +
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
                            "âœ… Media ready after attempt $attempt: " +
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
                            "âœ… Final WhatsApp file found by fallback scan " +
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
                        "â³ WhatsApp media not ready: " +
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
                        "âœ… Stale MediaStore row bypassed with physical file: " +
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

/*
 * ============================================================
 * Source file before compacting: WhatsAppMediaObserver.kt
 * ============================================================
 */

class WhatsAppMediaObserver(
    private val basePath: String,
    private val folderName: String,
    private val onFileDetected: (String, String) -> Unit
) {
    private val TAG = "WhatsAppMediaObserver"
    private var mainObserver: FileObserver? = null
    private val subObservers = mutableMapOf<String, FileObserver>()

    fun start() {
        // 1. Observe the root directory (e.g., WhatsApp Voice Notes)
        mainObserver = createObserver(basePath)
        mainObserver?.startWatching()

        // 2. Crucial for Voice Notes: Scan and observe existing week subfolders instantly
        val rootDir = File(basePath)
        if (rootDir.exists() && rootDir.isDirectory) {
            rootDir.listFiles { file -> file.isDirectory }?.forEach { subDir ->
                startWatchingSubDir(subDir.absolutePath)
            }
        }
    }

    private fun createObserver(path: String): FileObserver {
        // ðŸŒŸ Use CREATE, CLOSE_WRITE, and MOVED_TO for maximum speed
        return object : FileObserver(File(path), CREATE or CLOSE_WRITE or MOVED_TO) {

            override fun onEvent(event: Int, pathInside: String?) {
                if (pathInside == null || pathInside.endsWith(".tmp")) return

                val fullPath = "$path/$pathInside"
                val file = File(fullPath)

                if (file.isDirectory) {
                    Log.d(TAG, "ðŸ“ New weekly folder detected: $pathInside")
                    startWatchingSubDir(fullPath)
                } else {
                    processDetectedFile(file, fullPath)
                }
            }
        }
    }

    private fun startWatchingSubDir(subDirPath: String) {
        if (!subObservers.containsKey(subDirPath)) {
            try {
                // ðŸŒŸ Added CREATE here to catch files before they are even finished writing
                val subObserver = object : FileObserver(File(subDirPath), CREATE or CLOSE_WRITE or MOVED_TO) {
                    override fun onEvent(event: Int, pathInside: String?) {
                        if (pathInside == null || pathInside.endsWith(".tmp")) return
                        val fullPath = "$subDirPath/$pathInside"
                        val file = File(fullPath)

                        if (file.isFile) {
                            processDetectedFile(file, fullPath)
                        }
                    }
                }
                subObserver.startWatching()
                subObservers[subDirPath] = subObserver
                Log.d(TAG, "ðŸ” Subfolder observer armed: ${File(subDirPath).name}")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach observer to subfolder: $subDirPath", e)
            }
        }
    }

    private fun processDetectedFile(file: File, fullPath: String) {
        val lowerName = file.name.lowercase()

        if (lowerName.endsWith(".opus") || lowerName.endsWith(".m4a") || lowerName.contains("ptt") ||
            lowerName.endsWith(".mp3") || lowerName.endsWith(".wav") || lowerName.endsWith(".aac") ||
            lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") || lowerName.endsWith(".png") ||
            lowerName.endsWith(".mp4") || lowerName.endsWith(".pdf") || lowerName.endsWith(".doc") ||
            lowerName.endsWith(".docx") || lowerName.endsWith(".webp")
        ) {
            Log.d(TAG, "ðŸŽ¯ Media discovered: ${file.name}")
            onFileDetected(fullPath, folderName)
        }
    }

    fun stop() {
        mainObserver?.stopWatching()
        for (observer in subObservers.values) {
            observer.stopWatching()
        }
        subObservers.clear()
        Log.d(TAG, "ðŸ›‘ Observers disarmed for $folderName")
    }
}

/*
 * ============================================================
 * Source file before compacting: MediaCorrelationEngine.kt
 * ============================================================
 */

class MediaCorrelationEngine {

    companion object {
        private const val TAG = "BugTracker"

        /*
         * Wait before assigning a media file.
         * Reduced for maximum recovery speed of "deleted immediately" messages.
         */
        private const val MATCH_STABILIZATION_MS = 500L

        /*
         * A media file may appear shortly before its notification.
         */
        private const val MAX_MEDIA_BEFORE_NOTIFICATION_MS = 10_000L

        /*
         * A media file may appear after its notification, but an old
         * notification must not capture a much newer media file.
         */
        private const val MAX_MEDIA_AFTER_NOTIFICATION_MS = 30_000L

        private const val MEDIA_RETENTION_MS = 120_000L
        private const val CONSUMED_KEY_RETENTION_MS = 120_000L
        private const val POLL_INTERVAL_MS = 250L
    }

    private data class PendingRequest(
        val id: Long,
        val expectedKind: MediaKind,
        val sender: String,
        val notificationTime: Long,
        val expiresAt: Long,
        var matchedMedia: BackedUpMedia? = null
    )

    private data class MatchCandidate(
        val request: PendingRequest,
        val media: BackedUpMedia,
        val timeDifferenceMs: Long,
        val matchesActiveChat: Boolean
    )

    private val mutex = Mutex()

    private val recentMedia =
        ArrayDeque<BackedUpMedia>()

    private val pendingRequests =
        mutableListOf<PendingRequest>()

    /*
     * Key: media unique key
     * Value: time at which it was consumed
     */
    private val consumedKeys =
        mutableMapOf<String, Long>()

    private val requestIdGenerator =
        AtomicLong(0L)

    /**
     * Called when WhatsAppMediaStoreObserver copies a new media file.
     */
    suspend fun addMedia(
        media: BackedUpMedia
    ) {
        mutex.withLock {
            val now = System.currentTimeMillis()

            cleanOldEntriesLocked(now)

            val alreadyQueued =
                recentMedia.any { queuedMedia ->
                    queuedMedia.key == media.key
                }

            val alreadyConsumed =
                consumedKeys.containsKey(media.key)

            if (alreadyQueued || alreadyConsumed) {
                Log.d(
                    TAG,
                    "Duplicate media ignored by correlation engine: " +
                            media.displayName
                )

                return@withLock
            }

            recentMedia.addLast(media)

            Log.d(
                TAG,
                "ðŸ“¥ Media queued for correlation: " +
                        "name=${media.displayName}, " +
                        "kind=${media.kind}, " +
                        "detectedAt=${media.detectedAt}"
            )

            /*
             * This normally does not match immediately because the media
             * must remain queued for MATCH_STABILIZATION_MS.
             */
            matchPendingRequestsLocked(now)
        }
    }

    /**
     * Called for each WhatsApp notification that expects a media file.
     *
     * All pending notifications are compared together, so an older
     * notification cannot simply take the first available file.
     */
    suspend fun awaitMatch(
        expectedKind: MediaKind,
        notificationTime: Long,
        sender: String,
        timeoutMs: Long = 40_000L
    ): BackedUpMedia? {

        val requestCreatedAt =
            System.currentTimeMillis()

        val request = PendingRequest(
            id = requestIdGenerator.incrementAndGet(),
            expectedKind = expectedKind,
            sender = sender,
            notificationTime = notificationTime,
            expiresAt = requestCreatedAt + timeoutMs
        )

        mutex.withLock {
            cleanOldEntriesLocked(requestCreatedAt)

            pendingRequests.add(request)

            Log.d(
                TAG,
                "ðŸ”Ž Correlation request queued: " +
                        "request=${request.id}, " +
                        "kind=$expectedKind, " +
                        "notificationTime=$notificationTime"
            )

            matchPendingRequestsLocked(requestCreatedAt)
        }

        val timeoutResult =
            withTimeoutOrNull(timeoutMs) {
                while (true) {
                    val match =
                        mutex.withLock {
                            val now =
                                System.currentTimeMillis()

                            cleanOldEntriesLocked(now)
                            matchPendingRequestsLocked(now)

                            request.matchedMedia
                        }

                    if (match != null) {
                        return@withTimeoutOrNull match
                    }

                    delay(POLL_INTERVAL_MS)
                }

                @Suppress("UNREACHABLE_CODE")
                null
            }

        /*
         * Protect against a match happening at almost exactly the same
         * moment as the timeout.
         */
        val finalResult =
            mutex.withLock {
                val match =
                    timeoutResult ?: request.matchedMedia

                pendingRequests.removeAll { pendingRequest ->
                    pendingRequest.id == request.id
                }

                match
            }

        if (finalResult == null) {
            Log.w(
                TAG,
                "âš ï¸ Correlation timed out: " +
                        "request=${request.id}, " +
                        "kind=$expectedKind"
            )
        }

        return finalResult
    }

    /**
     * Globally matches pending notifications and media files.
     *
     * Candidate pairs are sorted by the smallest time difference.
     * This means the closest notification gets the media file.
     */
    private fun matchPendingRequestsLocked(
        now: Long
    ) {
        val availableRequests =
            pendingRequests.filter { request ->
                request.matchedMedia == null &&
                        request.expiresAt >= now
            }

        if (availableRequests.isEmpty()) {
            return
        }

        val availableMedia =
            recentMedia.filter { media ->
                media.key !in consumedKeys &&
                        now - media.detectedAt >=
                        MATCH_STABILIZATION_MS
            }

        if (availableMedia.isEmpty()) {
            return
        }

        val candidates =
            mutableListOf<MatchCandidate>()

        for (request in availableRequests) {
            for (media in availableMedia) {
                if (media.kind != request.expectedKind) {
                    continue
                }

                /*
                 * Positive:
                 * media appeared after notification.
                 *
                 * Negative:
                 * media appeared before notification.
                 */
                val mediaTimeDifference =
                    media.detectedAt -
                            request.notificationTime

                val isInsideAllowedWindow =
                    mediaTimeDifference >=
                            -MAX_MEDIA_BEFORE_NOTIFICATION_MS &&
                            mediaTimeDifference <=
                            MAX_MEDIA_AFTER_NOTIFICATION_MS

                if (!isInsideAllowedWindow) {
                    continue
                }

                val matchesActiveChat = 
                    request.sender.equals(ActiveChatTracker.currentChatName, ignoreCase = true)

                candidates.add(
                    MatchCandidate(
                        request = request,
                        media = media,
                        timeDifferenceMs =
                            abs(mediaTimeDifference),
                        matchesActiveChat = matchesActiveChat
                    )
                )
            }
        }

        if (candidates.isEmpty()) {
            return
        }

        /*
         * Choose the best notification/media pair.
         * 
         * 1. Prefer matches that correspond to the currently active chat on screen.
         * 2. Then prefer the smallest time difference.
         * 3. Finally, prefer the newer notification.
         */
        val sortedCandidates =
            candidates.sortedWith(
                compareByDescending<MatchCandidate> {
                    it.matchesActiveChat
                }.thenBy {
                    it.timeDifferenceMs
                }.thenByDescending {
                    it.request.notificationTime
                }
            )

        val matchedRequestIds =
            mutableSetOf<Long>()

        val matchedMediaKeys =
            mutableSetOf<String>()

        for (candidate in sortedCandidates) {
            val request =
                candidate.request

            val media =
                candidate.media

            if (request.id in matchedRequestIds) {
                continue
            }

            if (media.key in matchedMediaKeys) {
                continue
            }

            if (request.matchedMedia != null) {
                continue
            }

            request.matchedMedia = media

            matchedRequestIds.add(request.id)
            matchedMediaKeys.add(media.key)

            consumedKeys[media.key] = now

            val signedDifference =
                media.detectedAt -
                        request.notificationTime

            Log.d(
                TAG,
                "âœ… Best media match selected: " +
                        "request=${request.id}, " +
                        "name=${media.displayName}, " +
                        "kind=${media.kind}, " +
                        "difference=${signedDifference}ms"
            )
        }

        /*
         * Remove matched files from the available media queue.
         */
        val mediaIterator =
            recentMedia.iterator()

        while (mediaIterator.hasNext()) {
            val media =
                mediaIterator.next()

            if (media.key in matchedMediaKeys) {
                mediaIterator.remove()
            }
        }

        /*
         * Requests can be removed from the shared queue after assigning
         * the result. awaitMatch() still holds its local request object.
         */
        pendingRequests.removeAll { request ->
            request.id in matchedRequestIds
        }
    }

    private fun cleanOldEntriesLocked(
        now: Long
    ) {
        val mediaIterator =
            recentMedia.iterator()

        while (mediaIterator.hasNext()) {
            val media =
                mediaIterator.next()

            if (
                now - media.detectedAt >
                MEDIA_RETENTION_MS
            ) {
                mediaIterator.remove()
            }
        }

        val consumedIterator =
            consumedKeys.entries.iterator()

        while (consumedIterator.hasNext()) {
            val entry =
                consumedIterator.next()

            if (
                now - entry.value >
                CONSUMED_KEY_RETENTION_MS
            ) {
                consumedIterator.remove()
            }
        }

        pendingRequests.removeAll { request ->
            request.matchedMedia == null &&
                    request.expiresAt < now
        }
    }
}

/*
 * ============================================================
 * Source file before compacting: WhatsAppChatNormalizer.kt
 * ============================================================
 */

object WhatsAppChatNormalizer {
    /**
     * Removes WhatsApp's changing message-count suffix, app prefixes, and handles group separators.
     * Example: "Leb suppliers 02 purchases: ~ Abed" -> "Leb suppliers 02 purchases"
     */
    fun normalize(rawTitle: String): String {
        val appPrefix = Regex(
            pattern = """^\s*(?:WA\s+Business|WhatsApp\s+Business|WhatsApp)\s*:\s*""",
            option = RegexOption.IGNORE_CASE
        )

        val messageCountSuffix = Regex(
            pattern = """\s*\(\s*\p{Nd}+\s+(?:messages?|Ø±Ø³Ø§Ø¦Ù„|Ø±Ø³Ø§Ù„Ø©)[^)]*\)\s*""",
            option = RegexOption.IGNORE_CASE
        )

        var title = rawTitle
            .replace(appPrefix, "")
            .replace(messageCountSuffix, "")
            .trim()

        // Handle "GroupName: ~ Sender" (Used in some group notifications)
        if (title.contains(": ~ ")) {
            title = title.substringBefore(": ~ ").trim()
        } 
        // Handle "Sender : GroupName"
        else if (title.contains(" : ")) {
            title = title.substringAfterLast(" : ").trim()
        } 
        // Handle "Sender: GroupName" where sender name is short
        else if (title.contains(":")) {
            val parts = title.split(":")
            if (parts.size > 1 && parts[0].length < parts[1].length) {
                title = parts[1].trim()
            }
        }

        return title.trim()
    }

    /**
     * Determines if a message should be displayed on the right side.
     */
    fun isOutgoing(message: DeletedMessage): Boolean {
        // 1. Explicitly tagged as "Me"
        if (message.senderName == "Me" || message.senderName.endsWith(":Me")) {
            return true
        }

        val text = message.messageText.lowercase()
        
        // 2. System notifications for outgoing actions (English & Arabic)
        if (text.contains("calling...") || 
            text.contains("ringing...") || 
            text.contains("ongoing voice call") ||
            text.contains("ongoing video call") ||
            text.contains("Ø¬Ø§Ø±ÙŠ Ø§Ù„Ø§ØªØµØ§Ù„") || // Calling...
            text.contains("ÙŠØ±Ù†") ||          // Ringing...
            text.contains("Ù…ÙƒØ§Ù„Ù…Ø© ØµÙˆØªÙŠØ© Ø¬Ø§Ø±ÙŠØ©") || 
            text.contains("Ù…ÙƒØ§Ù„Ù…Ø© ÙÙŠØ¯ÙŠÙˆ Ø¬Ø§Ø±ÙŠØ©") ||
            text.contains("(sent)") ||
            text.contains("(ØªÙ… Ø§Ù„Ø¥Ø±Ø³Ø§Ù„)")) {
            return true
        }

        return false
    }
}

/*
 * ============================================================
 * Source file before compacting: WhatsAppAccessibilityService.kt
 * ============================================================
 */

class WhatsAppAccessibilityService : AccessibilityService() {

    private val TAG = "AccessibilityService"

    private val heartbeatHandler = Handler(Looper.getMainLooper())

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            updateHeartbeat()
            Log.d(TAG, "Accessibility heartbeat updated by timer")
            heartbeatHandler.postDelayed(this, 60_000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        Log.d(TAG, "Accessibility Service Connected")

        updateHeartbeat()

        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        heartbeatHandler.post(heartbeatRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        updateHeartbeat()

        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.d("BugTracker", "Accessibility Heartbeat: Window changed")
        }

        if (event == null) return

        val packageName = event.packageName?.toString()
        if (packageName != "com.whatsapp" && packageName != "com.whatsapp.w4b") return

        val rootNode = rootInActiveWindow ?: return

        AccessibilityAutomation.handle(
            context = applicationContext,
            rootNode = rootNode
        )

        val chatName = findChatName(rootNode, packageName)

        if (chatName != null && chatName != "WhatsApp" && chatName != "WhatsApp Business") {
            val cleanChatName = WhatsAppChatNormalizer.normalize(chatName)

            ActiveChatTracker.currentChatName = cleanChatName

            Log.d("BugTracker", "Screen Reader sees open chat with: $cleanChatName")
        } else {
            ActiveChatTracker.currentChatName = null
            Log.d("BugTracker", "Screen Reader failed or chat closed. Current value is null")
        }
    }

    private fun findChatName(
        rootNode: AccessibilityNodeInfo,
        pkg: String
    ): String? {
        val commonIds = listOf(
            "$pkg:id/conversation_contact_name",
            "$pkg:id/conversation_contact_name_text",
            "$pkg:id/contact_name",
            "$pkg:id/title",
            "$pkg:id/toolbar"
        )

        for (id in commonIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            if (!nodes.isNullOrEmpty()) {
                for (node in nodes) {
                    val text = node.text?.toString()?.trim()
                    if (!text.isNullOrBlank() &&
                        text != "WhatsApp" &&
                        text != "WhatsApp Business"
                    ) {
                        return text
                    }
                }
            }
        }

        return scanForHeaderName(rootNode)
    }

    private fun scanForHeaderName(node: AccessibilityNodeInfo?): String? {
        if (node == null) return null

        val text = node.text?.toString()?.trim()

        if (!text.isNullOrBlank() &&
            text != "WhatsApp" &&
            text != "WhatsApp Business"
        ) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)

            if (bounds.top in 0..300 && bounds.left < 700) {
                return text
            }
        }

        for (i in 0 until node.childCount) {
            val result = scanForHeaderName(node.getChild(i))
            if (result != null) return result
        }

        return null
    }

    override fun onInterrupt() {
        Log.e(TAG, "Service Interrupted")
    }

    override fun onDestroy() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        updateHeartbeat()
        Log.e(TAG, "Accessibility Service Destroyed")
        super.onDestroy()
    }

    private fun updateHeartbeat() {
        val prefs = getSharedPreferences(
            "ServiceHealth",
            MODE_PRIVATE
        )

        prefs.edit()
            .putLong(
                "last_accessibility_heartbeat",
                System.currentTimeMillis()
            )
            .apply()
    }
}

