package com.example.whatsapprecovery

import android.app.Notification
import android.os.Build
import android.os.Environment
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs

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
        Log.d(TAG, "NotificationService created — sender-safe correlation enabled")

        mediaObserver = WhatsAppMediaStoreObserver(
            context = applicationContext,
            scope = serviceScope
        ) { detectedMedia ->
            // ... (existing callback logic)
            Log.d(
                TAG,
                "➡️ Observer callback received: " +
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
                        "➡️ Calling mediaCorrelationEngine.addMedia()"
                    )
                    mediaCorrelationEngine.addMedia(detectedMedia)
                }

                Log.d(
                    TAG,
                    "✅ mediaCorrelationEngine.addMedia() completed"
                )

            } catch (exception: CancellationException) {
                throw exception

            } catch (exception: Exception) {
                Log.e(
                    TAG,
                    "❌ mediaCorrelationEngine.addMedia() failed for " +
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
                Log.d(TAG, "📂 Starting FileObserver for $label: $path")
                val observer = WhatsAppMediaObserver(path, label) { fullPath, _ ->
                    Log.d(TAG, "🎯 FileObserver detected file: $fullPath")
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

        Log.d(TAG, "✅ Notification listener connected")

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
        Log.e(TAG, "⚠️ Notification listener disconnected. Attempting to request rebind...")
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
            chatName = normalizeWhatsAppChatTitle(rawTitle.substringAfter(":"))
            senderName = rawTitle.substringBefore(":").trim()
            finalMessageText = "[$senderName]: $rawText"
        } else if (rawText.contains(":")) {
            // Case: Title is "Group Name", Text is "Sender: Message"
            chatName = normalizeWhatsAppChatTitle(rawTitle)
            senderName = rawText.substringBefore(":").trim()
            val actualContent = rawText.substringAfter(":").trim()
            
            // Validate if it's really a sender name (usually short, no spaces or special chars unless it's a contact)
            if (senderName.length < 40) { 
                finalMessageText = "[$senderName]: $actualContent"
            } else {
                // False positive for a colon in the message
                chatName = normalizeWhatsAppChatTitle(rawTitle)
                senderName = chatName
                finalMessageText = rawText
            }
        } else {
            // Individual chat
            chatName = normalizeWhatsAppChatTitle(rawTitle)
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
                "♻️ Duplicate notification blocked: " +
                        "$chatName — $finalMessageText"
            )
            return
        }

        val mediaKind =
            detectMediaKindFromNotification(finalMessageText)

        Log.d(
            TAG,
            "📨 WhatsApp notification received: " +
                    "package=$packageName, " +
                    "chat=$chatName, " +
                    "sender=$senderName, " +
                    "text=$finalMessageText, " +
                    "kind=${mediaKind ?: "TEXT"}"
        )

        val isViewOnce = finalMessageText.contains("view once", ignoreCase = true) || 
                         finalMessageText.contains("عرض لمرة واحدة", ignoreCase = true)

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
            Log.d(TAG, "🎯 Outgoing media matched with active chat: $activeChat")
            activeChat
        } else {
            Log.w(TAG, "⚠️ Outgoing media detected but no active chat found. Using 'Sent Media'")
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
                successLog = "✅ Outgoing ${media.kind.name} saved for $senderName"
            )
        }
    }

    /**
     * Removes MIUI/WhatsApp prefixes and WhatsApp message-count suffixes.
     */
    private fun normalizeWhatsAppChatTitle(
        rawTitle: String
    ): String {

        val appPrefix = Regex(
            pattern = """^\s*(?:WA\s+Business|WhatsApp\s+Business|WhatsApp)\s*:\s*""",
            option = RegexOption.IGNORE_CASE
        )

        // Improved regex to handle cases where "messages" might be followed by other text or brackets
        val messageCountSuffix = Regex(
            pattern = """\s*\(\s*\p{Nd}+\s+(?:messages?|رسائل|رسالة)[^)]*\)\s*""",
            option = RegexOption.IGNORE_CASE
        )

        var title = rawTitle
            .replace(appPrefix, "")
            .replace(messageCountSuffix, "")
            .trim()

        // Handle "Sender : Group Name" or "Sender @ Group Name"
        // In group notifications, sometimes the sender name is prefixed with a colon or tilde
        if (title.contains(" : ")) {
            title = title.substringAfterLast(" : ").trim()
        } else if (title.contains(":")) {
            // Check if it looks like "Name:Group"
            val parts = title.split(":")
            if (parts.size > 1 && parts[0].length < parts[1].length) {
                title = parts[1].trim()
            }
        }

        return title.trim()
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
                    "✅ Text message saved: sender=$senderForSave"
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
                "🔎 Waiting for ${kindForMatch.name} media: " +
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
                    "✅ ${kindForMatch.name} correlation completed: " +
                            "sender=$senderForMatch, " +
                            "file=${matchedMedia.displayName}, " +
                            "difference=${differenceMs}ms, " +
                            "savedTimestamp=$timeForSave"
                )

                insertMessage(
                    message = deletedMessage,
                    successLog =
                        "✅ ${kindForMatch.name} matched and saved: " +
                                "sender=$senderForMatch, " +
                                "file=${matchedMedia.localPath}"
                )
            } else {
                insertMessage(
                    message = deletedMessage,
                    successLog =
                        "⚠️ ${kindForMatch.name} notification saved " +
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
                "❌ Database insertion failed: ${exception.message}",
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
                    text.contains("صورة متحركة") -> {
                MediaKind.GIF
            }

            text.contains("voice message") ||
                    text.contains("voice note") ||
                    text.contains("audio") ||
                    text.contains("رسالة صوتية") ||
                    text.contains("مقطع صوتي") ||
                    text.contains("صوتي") ||
                    text.contains("🎤") -> {
                MediaKind.VOICE
            }

            text.contains("video") ||
                    text.contains("فيديو") ||
                    text.contains("🎥") -> {
                MediaKind.VIDEO
            }

            text.contains("photo") ||
                    text.contains("image") ||
                    text.contains("media") ||
                    text.contains("picture") ||
                    text.contains("sticker") ||
                    text.contains("view once") ||
                    text.contains("عرض لمرة واحدة") ||
                    text.contains("صورة") ||
                    text.contains("وسائط") ||
                    text.contains("ملصق") ||
                    text.contains("📷") ||
                    text.contains("🖼") -> {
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
