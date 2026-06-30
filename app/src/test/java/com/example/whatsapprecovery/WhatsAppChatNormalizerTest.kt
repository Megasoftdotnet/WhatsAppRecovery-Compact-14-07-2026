package com.example.whatsapprecovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsAppChatNormalizerTest {

    @Test
    fun testNormalize() {
        val normalizer = WhatsAppChatNormalizer
        
        // 1. Basic cleaning
        assertEquals("John Doe", normalizer.normalize("John Doe"))
        assertEquals("John Doe", normalizer.normalize(" WA Business: John Doe "))
        assertEquals("John Doe", normalizer.normalize("WhatsApp: John Doe"))
        
        // 2. Message count suffix
        assertEquals("John Doe", normalizer.normalize("John Doe (5 messages)"))
        assertEquals("Group Name", normalizer.normalize("Group Name (12 messages)"))
        assertEquals("GroupName", normalizer.normalize("GroupName (2 messages)"))
        assertEquals("GroupName", normalizer.normalize("GroupName (3 رسائل)"))
        
        // 3. User's specific case: "GroupName: ~ Sender"
        assertEquals("Leb suppliers 02 purchases", normalizer.normalize("Leb suppliers 02 purchases: ~ Abed"))
        assertEquals("Family Group", normalizer.normalize("Family Group: ~ Mom"))
        
        // 4. "Sender : GroupName"
        assertEquals("Leb suppliers 02 purchases", normalizer.normalize("Abed : Leb suppliers 02 purchases"))
        
        // 5. Short prefix "Sender: GroupName"
        assertEquals("Project Alpha", normalizer.normalize("Ali: Project Alpha"))
    }

    @Test
    fun testIsOutgoing() {
        val normalizer = WhatsAppChatNormalizer
        
        // 1. Explicit "Me"
        assertTrue(normalizer.isOutgoing(createMsg("Me", "Hello")))
        assertTrue(normalizer.isOutgoing(createMsg("John:Me", "Hello")))
        
        // 2. Outgoing status text
        assertTrue(normalizer.isOutgoing(createMsg("John", "Calling...")))
        assertTrue(normalizer.isOutgoing(createMsg("John", "Ringing...")))
        assertTrue(normalizer.isOutgoing(createMsg("John", "Voice message (Sent)")))
    }

    private fun createMsg(sender: String, text: String): DeletedMessage {
        return DeletedMessage(
            id = 0,
            senderName = sender,
            messageText = text,
            timestamp = 0L,
            messageType = "Text",
            mediaFilePath = null,
            isDeleted = false,
            isViewOnce = false
        )
    }
}
