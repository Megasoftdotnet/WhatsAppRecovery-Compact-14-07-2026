package com.example.whatsapprecovery

data class ChatMessageGroup(
    val chatName: String,
    val messages: List<DeletedMessage>,
    val latestMessage: DeletedMessage
)

fun normalizeChatNameForGrouping(
    rawTitle: String
): String {
    return WhatsAppChatNormalizer.normalize(rawTitle)
}

fun collapseMessagesForMainList(
    messages: List<DeletedMessage>
): List<DeletedMessage> {

    return groupMessagesByChat(messages).map { group ->

        val latest = group.latestMessage

        latest.copy(
            senderName = group.chatName,
            messageText = if (group.messages.size > 1) {
                "${latest.messageText} • ${group.messages.size} messages"
            } else {
                latest.messageText
            }
        )
    }
}

fun groupMessagesByChat(
    messages: List<DeletedMessage>
): List<ChatMessageGroup> {

    return messages
        .groupBy { message ->
            normalizeChatNameForGrouping(
                message.senderName
            )
        }
        .mapNotNull { (chatName, chatMessages) ->

            val sortedMessages =
                chatMessages.sortedByDescending {
                    it.timestamp
                }

            val latestMessage =
                sortedMessages.firstOrNull()
                    ?: return@mapNotNull null

            ChatMessageGroup(
                chatName = chatName,
                messages = sortedMessages,
                latestMessage = latestMessage
            )
        }
        .sortedByDescending {
            it.latestMessage.timestamp
        }
}