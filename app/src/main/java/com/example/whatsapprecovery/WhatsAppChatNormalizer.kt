package com.example.whatsapprecovery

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
            pattern = """\s*\(\s*\p{Nd}+\s+(?:messages?|رسائل|رسالة)[^)]*\)\s*""",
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
            text.contains("جاري الاتصال") || // Calling...
            text.contains("يرن") ||          // Ringing...
            text.contains("مكالمة صوتية جارية") || 
            text.contains("مكالمة فيديو جارية") ||
            text.contains("(sent)") ||
            text.contains("(تم الإرسال)")) {
            return true
        }

        return false
    }
}
