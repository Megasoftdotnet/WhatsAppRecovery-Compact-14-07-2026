package com.example.whatsapprecovery

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.telephony.PhoneNumberUtils
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import java.util.Locale
import kotlin.math.max

object VoiceAssistantSettings {
    private const val PREFS = "voice_assistant_settings"
    private const val KEY_READ_ALOUD = "read_notifications_aloud"
    private const val KEY_AUTO_SEND = "auto_send_after_confirmation"
    private const val KEY_LANGUAGE = "recognition_language"

    fun readNotificationsAloud(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_READ_ALOUD, false)

    fun setReadNotificationsAloud(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_READ_ALOUD, enabled)
            .apply()
    }

    fun autoSendAfterConfirmation(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SEND, true)

    fun setAutoSendAfterConfirmation(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_SEND, enabled)
            .apply()
    }

    fun recognitionLanguage(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, "ar-LB")
            ?: "ar-LB"

    fun setRecognitionLanguage(context: Context, languageTag: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANGUAGE, languageTag)
            .apply()
    }
}

object AssistantSpeaker {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var textToSpeech: TextToSpeech? = null
    private var ready = false
    private val pending = ArrayDeque<String>()

    @Synchronized
    fun speak(context: Context, text: String) {
        val cleanText = text.trim()
        if (cleanText.isBlank()) return

        mainHandler.post {
            val appContext = context.applicationContext
            pending.addLast(cleanText)

            if (textToSpeech == null) {
                textToSpeech = TextToSpeech(appContext) { status ->
                    ready = status == TextToSpeech.SUCCESS
                    if (ready) {
                        applyPreferredLanguage(appContext)
                        flushQueue()
                    } else {
                        pending.clear()
                    }
                }
            } else if (ready) {
                applyPreferredLanguage(appContext)
                flushQueue()
            }
        }
    }

    private fun applyPreferredLanguage(context: Context) {
        val requested = Locale.forLanguageTag(
            VoiceAssistantSettings.recognitionLanguage(context)
        )
        val result = textToSpeech?.setLanguage(requested)
        if (
            result == TextToSpeech.LANG_MISSING_DATA ||
            result == TextToSpeech.LANG_NOT_SUPPORTED
        ) {
            textToSpeech?.setLanguage(Locale.getDefault())
        }
    }

    private fun flushQueue() {
        val engine = textToSpeech ?: return
        while (pending.isNotEmpty()) {
            val text = pending.removeFirst()
            engine.speak(
                text,
                TextToSpeech.QUEUE_ADD,
                null,
                "assistant-${System.nanoTime()}"
            )
        }
    }
}

object VoiceAssistantNotifier {
    fun announceIncoming(
        context: Context,
        chatName: String,
        messageText: String,
        mediaKind: MediaKind?
    ) {
        if (!VoiceAssistantSettings.readNotificationsAloud(context)) return

        val arabic = VoiceAssistantSettings.recognitionLanguage(context)
            .startsWith("ar", ignoreCase = true)

        val announcement = when (mediaKind) {
            MediaKind.VOICE -> if (arabic) {
                "$chatName بعتلك رسالة صوتية"
            } else {
                "$chatName sent you a voice message"
            }
            MediaKind.IMAGE -> if (arabic) {
                "$chatName بعتلك صورة"
            } else {
                "$chatName sent you an image"
            }
            MediaKind.VIDEO -> if (arabic) {
                "$chatName بعتلك فيديو"
            } else {
                "$chatName sent you a video"
            }
            MediaKind.GIF -> if (arabic) {
                "$chatName بعتلك صورة متحركة"
            } else {
                "$chatName sent you a GIF"
            }
            null -> if (arabic) {
                "$chatName قال: $messageText"
            } else {
                "$chatName said: $messageText"
            }
        }

        AssistantSpeaker.speak(context, announcement)
    }
}

data class ContactMatch(
    val displayName: String,
    val phoneNumber: String,
    val score: Double
)

object ContactResolver {
    fun findMatches(
        context: Context,
        spokenName: String,
        limit: Int = 5
    ): List<ContactMatch> {
        if (spokenName.isBlank()) return emptyList()
        if (
            context.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return emptyList()
        }

        val query = VoiceCommandParser.normalize(spokenName)
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
        )
        val byPhone = linkedMapOf<String, ContactMatch>()

        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            null
        )?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
            )
            val numberIndex = cursor.getColumnIndex(
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val normalizedIndex = cursor.getColumnIndex(
                ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
            )

            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIndex)?.trim().orEmpty()
                val rawNumber = cursor.getString(numberIndex)?.trim().orEmpty()
                val normalizedNumber = if (normalizedIndex >= 0) {
                    cursor.getString(normalizedIndex)?.trim().orEmpty()
                } else {
                    ""
                }
                if (name.isBlank() || rawNumber.isBlank()) continue

                val score = nameSimilarity(query, VoiceCommandParser.normalize(name))
                if (score < 0.42) continue

                val phone = normalizedNumber.ifBlank { rawNumber }
                val key = PhoneNumberUtils.normalizeNumber(phone).ifBlank { phone }
                val match = ContactMatch(name, phone, score)
                val previous = byPhone[key]
                if (previous == null || match.score > previous.score) {
                    byPhone[key] = match
                }
            }
        }

        return byPhone.values
            .sortedWith(
                compareByDescending<ContactMatch> { it.score }
                    .thenBy { it.displayName.length }
            )
            .take(limit)
    }

    private fun nameSimilarity(query: String, candidate: String): Double {
        if (query == candidate) return 1.0
        if (candidate.startsWith(query) || query.startsWith(candidate)) return 0.93
        if (candidate.contains(query) || query.contains(candidate)) return 0.86

        val queryTokens = query.split(' ').filter(String::isNotBlank)
        val candidateTokens = candidate.split(' ').filter(String::isNotBlank)
        if (queryTokens.any { token -> candidateTokens.any { it == token } }) {
            return 0.78
        }

        val distance = levenshtein(query, candidate)
        return 1.0 - distance.toDouble() / max(query.length, candidate.length).coerceAtLeast(1)
    }

    private fun levenshtein(first: String, second: String): Int {
        if (first.isEmpty()) return second.length
        if (second.isEmpty()) return first.length

        var previous = IntArray(second.length + 1) { it }
        var current = IntArray(second.length + 1)

        for (i in first.indices) {
            current[0] = i + 1
            for (j in second.indices) {
                val cost = if (first[i] == second[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            val swap = previous
            previous = current
            current = swap
        }

        return previous[second.length]
    }
}

object AppOpener {
    private val packageAliases = mapOf(
        "whatsapp" to "com.whatsapp",
        "واتساب" to "com.whatsapp",
        "واتس اب" to "com.whatsapp",
        "whatsapp business" to "com.whatsapp.w4b",
        "واتساب بزنس" to "com.whatsapp.w4b",
        "facebook" to "com.facebook.katana",
        "فيسبوك" to "com.facebook.katana",
        "فيس بوك" to "com.facebook.katana",
        "messenger" to "com.facebook.orca",
        "ماسنجر" to "com.facebook.orca",
        "instagram" to "com.instagram.android",
        "انستغرام" to "com.instagram.android",
        "youtube" to "com.google.android.youtube",
        "يوتيوب" to "com.google.android.youtube",
        "telegram" to "org.telegram.messenger",
        "تلغرام" to "org.telegram.messenger",
        "تيليغرام" to "org.telegram.messenger",
        "tiktok" to "com.zhiliaoapp.musically",
        "تيك توك" to "com.zhiliaoapp.musically",
        "chrome" to "com.android.chrome",
        "كروم" to "com.android.chrome"
    )

    fun open(context: Context, spokenAppName: String): Boolean {
        val normalized = VoiceCommandParser.normalize(spokenAppName)
            .removePrefix("ال")
            .trim()

        when (normalized) {
            "settings", "setting", "اعدادات", "الاعدادات" -> {
                return start(context, Intent(Settings.ACTION_SETTINGS))
            }
            "camera", "كاميرا", "الكاميرا" -> {
                return start(context, Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE))
            }
            "phone", "dialer", "تلفون", "هاتف", "الاتصال" -> {
                return start(context, Intent(Intent.ACTION_DIAL))
            }
        }

        packageAliases[normalized]?.let { packageName ->
            context.packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
                return start(context, intent)
            }
        }

        val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val candidates = context.packageManager.queryIntentActivities(
            launcherIntent,
            PackageManager.ResolveInfoFlags.of(0)
        )

        val best = candidates
            .map { resolveInfo ->
                val label = resolveInfo.loadLabel(context.packageManager)
                    ?.toString()
                    .orEmpty()
                val score = labelScore(normalized, VoiceCommandParser.normalize(label))
                Triple(resolveInfo, label, score)
            }
            .filter { it.third >= 0.55 }
            .maxByOrNull { it.third }
            ?: return false

        val packageName = best.first.activityInfo.packageName
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return false
        return start(context, intent)
    }

    private fun labelScore(query: String, label: String): Double {
        if (query == label) return 1.0
        if (label.startsWith(query) || query.startsWith(label)) return 0.9
        if (label.contains(query) || query.contains(label)) return 0.82
        return 0.0
    }

    private fun start(context: Context, intent: Intent): Boolean {
        return try {
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}

data class PendingAssistantAction(
    val type: String,
    val message: String,
    val contactName: String,
    val expiresAt: Long
)

object PendingAssistantActionStore {
    private const val PREFS = "pending_voice_action"
    private const val TYPE_SEND_TEXT = "SEND_TEXT"

    fun saveSendText(
        context: Context,
        contactName: String,
        message: String
    ) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("type", TYPE_SEND_TEXT)
            .putString("contact", contactName)
            .putString("message", message)
            .putLong("expires", System.currentTimeMillis() + 2 * 60 * 1000L)
            .apply()
    }

    fun get(context: Context): PendingAssistantAction? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val type = prefs.getString("type", null) ?: return null
        val expires = prefs.getLong("expires", 0L)
        if (expires < System.currentTimeMillis()) {
            clear(context)
            return null
        }
        return PendingAssistantAction(
            type = type,
            message = prefs.getString("message", "").orEmpty(),
            contactName = prefs.getString("contact", "").orEmpty(),
            expiresAt = expires
        )
    }

    fun isSendText(action: PendingAssistantAction): Boolean =
        action.type == TYPE_SEND_TEXT

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }
}

object WhatsAppLauncher {
    fun openChat(
        context: Context,
        contact: ContactMatch,
        message: String? = null,
        autoSend: Boolean = false
    ): Boolean {
        val packageName = installedWhatsAppPackage(context) ?: return false
        val phone = toWhatsAppPhone(contact.phoneNumber)
        if (phone.isBlank()) return false

        if (!message.isNullOrBlank() && autoSend) {
            PendingAssistantActionStore.saveSendText(
                context,
                contact.displayName,
                message
            )
        } else {
            PendingAssistantActionStore.clear(context)
        }

        val uri = Uri.Builder()
            .scheme("https")
            .authority("wa.me")
            .appendPath(phone)
            .apply {
                if (!message.isNullOrBlank()) {
                    appendQueryParameter("text", message)
                }
            }
            .build()

        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            `package` = packageName
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            PendingAssistantActionStore.clear(context)
            false
        }
    }

    private fun installedWhatsAppPackage(context: Context): String? {
        val manager = context.packageManager
        return listOf("com.whatsapp", "com.whatsapp.w4b")
            .firstOrNull { packageName ->
                try {
                    manager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
                    true
                } catch (_: PackageManager.NameNotFoundException) {
                    false
                }
            }
    }

    private fun toWhatsAppPhone(raw: String): String {
        val normalized = PhoneNumberUtils.normalizeNumber(raw)
        var digits = normalized.filter(Char::isDigit)
        if (digits.startsWith("00")) digits = digits.removePrefix("00")

        // Common Lebanese local formats: 03xxxxxx, 70xxxxxx, 71xxxxxx, etc.
        if (digits.startsWith("0") && digits.length in 7..9) {
            digits = "961" + digits.removePrefix("0")
        } else if (digits.length == 8 && digits.firstOrNull() in setOf('3', '7', '8')) {
            digits = "961$digits"
        }
        return digits
    }
}

object AccessibilityAutomation {
    private var lastExecutionAt = 0L

    fun handle(
        context: Context,
        rootNode: AccessibilityNodeInfo
    ) {
        val action = PendingAssistantActionStore.get(context) ?: return
        if (!PendingAssistantActionStore.isSendText(action)) return
        if (System.currentTimeMillis() - lastExecutionAt < 450L) return
        lastExecutionAt = System.currentTimeMillis()

        if (!treeContainsContact(rootNode, action.contactName)) return

        val editor = findEditableNode(rootNode) ?: return
        val currentText = editor.text?.toString().orEmpty()

        if (currentText != action.message) {
            val arguments = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    action.message
                )
            }
            editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            editor.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return
        }

        val sendButton = findSendButton(rootNode) ?: return
        if (clickNodeOrParent(sendButton)) {
            PendingAssistantActionStore.clear(context)
            val language = VoiceAssistantSettings.recognitionLanguage(context)
            val text = if (language.startsWith("ar", true)) {
                "تم ارسال الرسالة الى ${action.contactName}"
            } else {
                "Message sent to ${action.contactName}"
            }
            AssistantSpeaker.speak(context, text)
        }
    }

    fun isServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(
            context,
            WhatsAppAccessibilityService::class.java
        ).flattenToString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun treeContainsContact(
        node: AccessibilityNodeInfo?,
        contactName: String
    ): Boolean {
        if (node == null || contactName.isBlank()) return false

        val expected = VoiceCommandParser.normalize(contactName)
        val candidates = listOf(
            node.text?.toString().orEmpty(),
            node.contentDescription?.toString().orEmpty()
        )
        if (candidates.any { value ->
                val normalized = VoiceCommandParser.normalize(value)
                normalized == expected ||
                        normalized.contains(expected) ||
                        (normalized.length >= 3 && expected.contains(normalized))
            }) {
            return true
        }

        for (index in 0 until node.childCount) {
            if (treeContainsContact(node.getChild(index), contactName)) return true
        }
        return false
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && node.isEditable) return node
        for (index in 0 until node.childCount) {
            findEditableNode(node.getChild(index))?.let { return it }
        }
        return null
    }

    private fun findSendButton(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null

        val description = VoiceCommandParser.normalize(
            node.contentDescription?.toString().orEmpty()
        )
        val text = VoiceCommandParser.normalize(node.text?.toString().orEmpty())
        val viewId = node.viewIdResourceName.orEmpty().lowercase(Locale.ROOT)

        val sendWords = setOf("send", "ارسال", "envoyer")
        val looksLikeSend =
            sendWords.any { description == it || text == it } ||
                    viewId.endsWith(":id/send") ||
                    viewId.contains("send_button")
        val looksLikeMicrophone =
            description.contains("voice") ||
                    description.contains("microphone") ||
                    description.contains("صوت") ||
                    viewId.contains("voice_note")

        if (node.isVisibleToUser && looksLikeSend && !looksLikeMicrophone) {
            return node
        }

        for (index in 0 until node.childCount) {
            findSendButton(node.getChild(index))?.let { return it }
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        repeat(4) {
            if (current?.isClickable == true) {
                return current?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
            current = current?.parent
        }
        return false
    }
}
