# Voice Assistant Integration — Canonical Main Project

This build is based directly on the user-supplied canonical archive:
`WhatsAppRecovery-Compact-14-07-2026(1).zip`.

## Added without replacing existing recovery components

- `VoiceAssistantActivity.kt`: voice-command screen and confirmation flow.
- `VoiceCommandParser.kt`: Lebanese Arabic, Arabic, English, and French command parsing.
- `VoiceAssistantCore.kt`: contacts, app launching, WhatsApp deep links, text-to-speech, notification announcements, and guarded Accessibility automation.
- `activity_voice_assistant.xml`: assistant user interface.
- `VoiceCommandParserTest.kt`: parser regression tests.

## Existing code reused

- Existing `NotificationService` remains responsible for notifications and recovery.
- Existing `WhatsAppAccessibilityService` remains the only Accessibility service.
- Existing Room database and entities remain unchanged; only two read-only DAO queries were added.
- Existing media recovery is used to play recovered voice messages.

## Safety

- WhatsApp text is sent only after an explicit confirmation dialog.
- Pending sends expire after two minutes.
- Accessibility verifies the expected contact and exact message before tapping Send.
- Native microphone hold/release automation is intentionally not enabled.
