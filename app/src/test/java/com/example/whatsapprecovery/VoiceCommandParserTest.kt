package com.example.whatsapprecovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandParserTest {

    @Test
    fun opensFacebookInLebaneseArabic() {
        assertEquals(
            VoiceCommand.OpenApp("فيسبوك"),
            VoiceCommandParser.parse("فتحلي فيسبوك")
        )
    }

    @Test
    fun sendsLebaneseArabicText() {
        assertEquals(
            VoiceCommand.SendText(
                contactQuery = "مارونة",
                message = "رح اتاخر شوي"
            ),
            VoiceCommandParser.parse("بعت لمارونة إنو رح اتأخر شوي")
        )
    }

    @Test
    fun sendsEnglishText() {
        assertEquals(
            VoiceCommand.SendText(
                contactQuery = "marrouneh",
                message = "i will be late"
            ),
            VoiceCommandParser.parse(
                "Send a message to Marrouneh saying I will be late"
            )
        )
    }

    @Test
    fun readsLatestMessage() {
        assertEquals(
            VoiceCommand.ReadLatest("مارونة"),
            VoiceCommandParser.parse("شو بعتلي مارونة")
        )
    }

    @Test
    fun playsLatestVoiceMessage() {
        val parsed = VoiceCommandParser.parse("شغللي آخر فويس من مارونة")
        assertTrue(parsed is VoiceCommand.PlayLatestVoice)
        assertEquals("مارونة", (parsed as VoiceCommand.PlayLatestVoice).contactQuery)
    }
}
