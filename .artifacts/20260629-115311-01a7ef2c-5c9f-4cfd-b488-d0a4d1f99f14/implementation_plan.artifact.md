# Implementation Plan - Fix Duplicate Groups, Accessibility Status, and Chat Alignment

The user reported several issues:
1.  **Duplicate Groups**: WhatsApp groups appear multiple times in the main list.
2.  **Accessibility Status**: The app indicates "Accessibility: Not Working" even when enabled.
3.  **Chat Alignment**: Outgoing calls ("Calling...", "Ringing...") appear on the left, but should be on the right.
4.  **Sending Logic**: Ensure sending voice/text goes to the correct chat.

## Proposed Changes

### [Core Logic / Utilities]

#### [NEW] [WhatsAppChatNormalizer.kt](file:///C:/Users/User/AndroidStudioProjects/WhatsAppRecovery/app/src/main/java/com/example/whatsapprecovery/WhatsAppChatNormalizer.kt)

- Centralize normalization logic.
- **Improved Alignment Check**: Add a function to check if a message is "outgoing" based on text content (Calling, Ringing) or suffix (":Me").

```kotlin
package com.example.whatsapprecovery

object WhatsAppChatNormalizer {
    fun normalize(rawTitle: String): String {
        val appPrefix = Regex("""^\s*(?:WA\s+Business|WhatsApp\s+Business|WhatsApp)\s*:\s*""", RegexOption.IGNORE_CASE)
        val messageCountSuffix = Regex("""\s*\(\s*\p{Nd}+\s+(?:messages?|رسائل|رسالة)[^)]*\)\s*""", RegexOption.IGNORE_CASE)

        var title = rawTitle.replace(appPrefix, "").replace(messageCountSuffix, "").trim()

        if (title.contains(": ~ ")) title = title.substringBefore(": ~ ").trim()
        else if (title.contains(" : ")) title = title.substringAfterLast(" : ").trim()
        else if (title.contains(":")) {
            val parts = title.split(":")
            if (parts.size > 1 && parts[0].length < parts[1].length) title = parts[1].trim()
        }
        return title.trim()
    }

    fun isOutgoing(message: DeletedMessage): Boolean {
        if (message.senderName == "Me" || message.senderName.endsWith(":Me")) return true
        val text = message.messageText.lowercase()
        return text.contains("calling...") || text.contains("ringing...") || text.contains("(sent)")
    }
}
```

---

### [UI Components]

#### [MessageAdapter.kt](file:///C:/Users/User/AndroidStudioProjects/WhatsAppRecovery/app/src/main/java/com/example/whatsapprecovery/MessageAdapter.kt)

- Update `getItemViewType` to use `WhatsAppChatNormalizer.isOutgoing()`.
- This will move "Calling..." and "Ringing..." to the right side.

#### [MainActivity.kt](file:///C:/Users/User/AndroidStudioProjects/WhatsAppRecovery/app/src/main/java/com/example/whatsapprecovery/MainActivity.kt)

- Use `WhatsAppChatNormalizer.normalize()` for group grouping.
- Improve accessibility heartbeat logic (10-minute window).

#### [ChatDetailActivity.kt](file:///C:/Users/User/AndroidStudioProjects/WhatsAppRecovery/app/src/main/java/com/example/whatsapprecovery/ChatDetailActivity.kt)

- When sending a message or voice note, ensure it targets the *original* raw chat name if available, or the normalized one if not.
- **Constraint**: Since we only store the normalized name in some places, I'll ensure `senderName` passed to `ChatDetailActivity` is the clean one for WhatsApp URL intent.

---

### [Background Services]

#### [NotificationService.kt](file:///C:/Users/User/AndroidStudioProjects/WhatsAppRecovery/app/src/main/java/com/example/whatsapprecovery/NotificationService.kt)

- Tag outgoing media messages with `:Me` suffix to ensure they align right in the UI.

## Verification Plan

### Automated Tests
- `WhatsAppChatNormalizerTest.kt`:
    - `isOutgoing` for "Calling...", "Ringing...", and "Sender:Me".
    - `normalize` for group names.

### Manual Verification
- Check `ChatDetailActivity` layout in preview or code to confirm right/left alignment based on the new logic.
