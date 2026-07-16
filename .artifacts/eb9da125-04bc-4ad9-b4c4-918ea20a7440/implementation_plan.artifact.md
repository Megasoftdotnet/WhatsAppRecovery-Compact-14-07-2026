# Implementation Plan - Fix Conflicting Declarations in ChatUi.kt

The project is currently failing to build due to conflicting local variable declarations in `ChatUi.kt`. Specifically, `messageText` and `isVideo` are declared multiple times within the `onBindViewHolder` method of `MessageAdapter`. Additionally, there are several other syntax errors in the same block, such as missing variable prefixes and unresolved references.

## Proposed Changes

### [Component Name] - UI Layer

#### [MODIFY] [ChatUi.kt](file:///C:/Users/User/AndroidStudioProjects/WhatsAppRecovery-Compact-14-07-2026/app/src/main/java/com/example/ChatUi.kt)

I will refactor the message type detection logic in `MessageAdapter.onBindViewHolder` (lines 805-892) to:
- Use a single declaration for each message type boolean (`isVoice`, `isImage`, `isVideo`, `isGif`, `isSticker`, `isVideoCall`, `isVoiceCall`).
- Correctly use `message.messageType` and `message.messageText`.
- Fix the logic where boolean variables were being treated as strings (e.g., `messageText.contains(...)`).
- Remove redundant and conflicting code blocks.

The refactored logic will look like this:

```kotlin
        val text = message.messageText.orEmpty()
        val type = message.messageType.orEmpty().uppercase(Locale.ROOT)

        val isGif = type == "GIF" ||
                text.contains("gif", ignoreCase = true) ||
                text.contains("صورة متحركة", ignoreCase = true)

        val isSticker = type == "STICKER" ||
                text.contains("sticker", ignoreCase = true) ||
                text.contains("ملصق", ignoreCase = true) ||
                text.contains("ستيكر", ignoreCase = true)

        val isVideoCall = text.contains("video call", ignoreCase = true) ||
                text.contains("ongoing video call", ignoreCase = true) ||
                text.contains("مكالمة فيديو", ignoreCase = true)

        val isVoiceCall = text.contains("voice call", ignoreCase = true) ||
                text.contains("ongoing voice call", ignoreCase = true) ||
                text.contains("مكالمة صوتية", ignoreCase = true)

        val isVoice = !isVoiceCall && (
                type == "VOICE" || type == "AUDIO" ||
                text.contains("voice message", ignoreCase = true) ||
                text.contains("audio", ignoreCase = true) ||
                text.contains("مقطع صوتي", ignoreCase = true) ||
                text.contains("رسالة صوتية", ignoreCase = true) ||
                text.contains("🎤") || text.contains("🎙") || text.contains("①")
        )

        val isImage = type == "IMAGE" || type == "PHOTO" ||
                text.contains("sent a photo", ignoreCase = true) ||
                text.contains("sent an image", ignoreCase = true) ||
                text.contains("photo", ignoreCase = true) ||
                text.contains("image", ignoreCase = true) ||
                text.contains("صورة", ignoreCase = true) ||
                text.contains("📷")

        val isVideo = !isVideoCall && (
                type == "VIDEO" ||
                text.contains("sent a video", ignoreCase = true) ||
                text.contains("video", ignoreCase = true) ||
                text.contains("فيديو", ignoreCase = true) ||
                text.contains("مقطع فيديو", ignoreCase = true) ||
                text.contains("🎥")
        )
```

## Verification Plan

### Automated Tests
- Run `./gradlew :app:compileDebugKotlin` to verify the project builds successfully.

### Manual Verification
- Deploy the app to a device/emulator and verify that different types of messages (text, voice, image, video, sticker, gif) are displayed correctly with their respective icons and previews in the chat.
