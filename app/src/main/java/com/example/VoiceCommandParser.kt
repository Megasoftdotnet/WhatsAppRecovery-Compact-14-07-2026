package com.example.whatsapprecovery

import java.text.Normalizer
import java.util.Locale

sealed interface VoiceCommand {
    data class OpenApp(val appName: String) : VoiceCommand
    data class OpenChat(val contactQuery: String) : VoiceCommand
    data class SendText(
        val contactQuery: String,
        val message: String
    ) : VoiceCommand
    data class ReadLatest(val contactQuery: String?) : VoiceCommand
    data class PlayLatestVoice(val contactQuery: String?) : VoiceCommand
    data class PrepareVoiceMessage(val contactQuery: String) : VoiceCommand
    data class Unknown(val originalText: String) : VoiceCommand
}

object VoiceCommandParser {

    private val combiningMarks = Regex("\\p{M}+")
    private val arabicDiacritics = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u06D6-\\u06ED]")
    private val repeatedWhitespace = Regex("\\s+")

    fun parse(rawText: String): VoiceCommand {
        val original = rawText.trim()
        if (original.isBlank()) return VoiceCommand.Unknown(rawText)

        val text = normalize(original)

        parsePlayVoice(text)?.let { return it }
        parseReadLatest(text)?.let { return it }
        parsePrepareVoice(text)?.let { return it }
        parseSendText(text)?.let { return it }
        parseOpenChat(text)?.let { return it }
        parseOpenApp(text)?.let { return it }

        return VoiceCommand.Unknown(original)
    }

    fun normalize(value: String): String {
        var text = Normalizer.normalize(value, Normalizer.Form.NFKD)
            .replace(combiningMarks, "")
            .lowercase(Locale.ROOT)
            .replace("ـ", "")
            .replace(arabicDiacritics, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')
            .replace(Regex("[،,.!?؟:;]+"), " ")
            .replace(repeatedWhitespace, " ")
            .trim()

        val removable = listOf(
            "لو سمحت",
            "من فضلك",
            "please",
            "for me",
            "كرمال الله"
        )
        removable.forEach { phrase ->
            text = text.replace(phrase, " ")
        }

        return text.replace(repeatedWhitespace, " ").trim()
    }

    private fun parsePlayVoice(text: String): VoiceCommand.PlayLatestVoice? {
        val hasPlayVerb = listOf(
            "شغل", "شغللي", "شغلي", "اسمعني", "play", "listen"
        ).any(text::contains)
        val hasVoiceWord = listOf(
            "فويس", "رساله صوتيه", "رسالة صوتية", "voice message", "voice note", "audio message"
        ).any(text::contains)

        if (!hasPlayVerb || !hasVoiceWord) return null

        val contact = extractAfterMarker(
            text,
            listOf(" من ", " from ", " تبع ")
        )

        return VoiceCommand.PlayLatestVoice(contact?.takeIf(String::isNotBlank))
    }

    private fun parseReadLatest(text: String): VoiceCommand.ReadLatest? {
        val patterns = listOf(
            Regex("^(?:شو|ماذا) (?:بعت|بعث|ارسل)(?:ت)?لي(?: من)? (.+)$"),
            Regex("^(?:اقرا|اقرالي|اقرا لي|خبرني) (?:اخر|آخر)? ?(?:رساله|رسالة|مسج|message)(?: من)? ?(.*)$"),
            Regex("^read (?:the )?(?:latest|last) (?:message|text)(?: from)? ?(.*)$"),
            Regex("^what did (.+?) (?:send|text)(?: me)?$")
        )

        patterns.forEach { regex ->
            val match = regex.find(text) ?: return@forEach
            val contact = match.groupValues.getOrNull(1)?.trim().orEmpty()
            return VoiceCommand.ReadLatest(contact.takeIf(String::isNotBlank))
        }

        if (
            (text.contains("اقرالي") || text.contains("read")) &&
            (text.contains("اخر رساله") || text.contains("latest message"))
        ) {
            return VoiceCommand.ReadLatest(
                extractAfterMarker(text, listOf(" من ", " from "))
            )
        }

        return null
    }

    private fun parsePrepareVoice(text: String): VoiceCommand.PrepareVoiceMessage? {
        val hasSendVerb = listOf(
            "بعت", "ابعث", "ابعت", "ارسل", "رسل", "send"
        ).any { text.startsWith(it) || text.contains(" $it ") }
        val hasVoiceWord = listOf(
            "فويس", "رساله صوتيه", "رسالة صوتية", "voice message", "voice note"
        ).any(text::contains)

        if (!hasSendVerb || !hasVoiceWord) return null

        val contact = extractAfterMarker(
            text,
            listOf(" الى ", " الي ", " ل ", " to ")
        ) ?: text
            .replace(Regex("^(?:بعت|ابعث|ابعت|ارسل|رسل|send)\\s+"), "")
            .replace(Regex("(?:فويس|رساله صوتيه|رسالة صوتية|voice message|voice note)"), "")
            .trim()
            .removePrefix("ل")
            .trim()

        return contact.takeIf(String::isNotBlank)
            ?.let(VoiceCommand::PrepareVoiceMessage)
    }

    private fun parseSendText(text: String): VoiceCommand.SendText? {
        val explicitPatterns = listOf(
            Regex("^(?:بعت|ابعث|ابعت|ارسل|رسل) (?:رساله |رسالة |مسج )?ل?(.+?) (?:انو|انه|قولها|قله|قول له|قول لها) (.+)$"),
            Regex("^قل ل?(.+?) (.+)$"),
            Regex("^send (?:a )?(?:message|text)? to (.+?) (?:saying|that|and say) (.+)$"),
            Regex("^send (.+?) (?:saying|that|and say) (.+)$"),
            Regex("^text (.+?) (?:saying|that) (.+)$"),
            Regex("^envoie (?:un )?message a (.+?) (?:en disant|que) (.+)$")
        )

        explicitPatterns.forEach { regex ->
            val match = regex.find(text) ?: return@forEach
            val contact = match.groupValues[1].trim()
            val message = match.groupValues[2].trim()
            if (contact.isNotBlank() && message.isNotBlank()) {
                return VoiceCommand.SendText(contact, message)
            }
        }

        val fallback = Regex(
            "^(?:بعت|ابعث|ابعت|ارسل|رسل|send|text) (?:رساله |رسالة |مسج |message )?ل?([^ ]+) (.+)$"
        ).find(text)

        if (fallback != null) {
            val contact = fallback.groupValues[1].trim()
            val message = fallback.groupValues[2].trim()
            if (contact.isNotBlank() && message.isNotBlank()) {
                return VoiceCommand.SendText(contact, message)
            }
        }

        return null
    }

    private fun parseOpenChat(text: String): VoiceCommand.OpenChat? {
        val patterns = listOf(
            Regex("^(?:افتح|فتحلي|افتحلي) (?:شات|محادثه|محادثة) (?:مع )?(.+)$"),
            Regex("^(?:روح|روحلي) (?:ع|على|عال) (?:شات|محادثه|محادثة) (.+)$"),
            Regex("^open (?:the )?(?:chat|conversation) (?:with )?(.+)$")
        )

        patterns.forEach { regex ->
            val match = regex.find(text) ?: return@forEach
            val contact = match.groupValues[1].trim()
            if (contact.isNotBlank()) return VoiceCommand.OpenChat(contact)
        }

        return null
    }

    private fun parseOpenApp(text: String): VoiceCommand.OpenApp? {
        val patterns = listOf(
            Regex("^(?:افتح|افتحلي|فتحلي|شغل|شغللي|شغلي) (.+)$"),
            Regex("^(?:روح|روحلي) (?:ع|على|عال) ?(.+)$"),
            Regex("^(?:open|launch|start) (.+)$"),
            Regex("^(?:ouvre|lance) (.+)$")
        )

        patterns.forEach { regex ->
            val match = regex.find(text) ?: return@forEach
            val app = match.groupValues[1]
                .trim()
                .removePrefix("ال")
                .trim()
            if (app.isNotBlank()) return VoiceCommand.OpenApp(app)
        }

        return null
    }

    private fun extractAfterMarker(
        text: String,
        markers: List<String>
    ): String? {
        markers.forEach { marker ->
            val index = text.lastIndexOf(marker)
            if (index >= 0) {
                return text.substring(index + marker.length).trim()
            }
        }
        return null
    }
}
