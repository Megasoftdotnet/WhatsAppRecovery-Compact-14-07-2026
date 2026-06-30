package com.example.whatsapprecovery

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SenderAdapter(
    private var allChats: List<DeletedMessage>,
    private val onItemClick: (DeletedMessage) -> Unit,
    private val onItemLongClick: (DeletedMessage) -> Unit
) : RecyclerView.Adapter<SenderAdapter.SenderViewHolder>() {

    /*
     * This is the list currently displayed.
     * It may contain all chats or filtered search results.
     */
    private var filteredChats: List<DeletedMessage> = emptyList()

    init {
        val groupedChats = collapseChatsBySender(allChats)

        allChats = groupedChats
        filteredChats = groupedChats
    }

    class SenderViewHolder(view: View) :
        RecyclerView.ViewHolder(view) {

        val tvSenderName: TextView =
            view.findViewById(R.id.tvSenderName)

        val tvLastMessage: TextView =
            view.findViewById(R.id.tvLastMessage)

        val tvTime: TextView =
            view.findViewById(R.id.tvLastMessageTime)
    }

    override fun onCreateViewHolder(
        parent: ViewGroup,
        viewType: Int
    ): SenderViewHolder {

        val view = LayoutInflater
            .from(parent.context)
            .inflate(
                R.layout.item_sender,
                parent,
                false
            )

        return SenderViewHolder(view)
    }

    override fun onBindViewHolder(
        holder: SenderViewHolder,
        position: Int
    ) {
        val chat = filteredChats[position]

        holder.tvSenderName.text =
            chat.senderName

        val previewText =
            when (
                chat.messageType
                    ?.uppercase(Locale.ROOT)
            ) {
                "VOICE", "AUDIO" -> {
                    "🎙️ Voice message"
                }

                "IMAGE" -> {
                    if (chat.messageText.contains("Sticker", ignoreCase = true) ||
                        chat.messageText.contains("ملصق", ignoreCase = true)) {
                        "✨ Sticker"
                    } else {
                        "🖼️ Photo"
                    }
                }

                "VIDEO" -> {
                    "📹 Video"
                }

                "GIF" -> {
                    "🎞️ GIF"
                }

                else -> {
                    chat.messageText
                }
            }

        holder.tvLastMessage.text =
            previewText

        holder.tvTime.text =
            formatTime(chat.timestamp)

        holder.itemView.setOnClickListener {
            onItemClick(chat)
        }

        holder.itemView.setOnLongClickListener {
            onItemLongClick(chat)
            true
        }
    }

    override fun getItemCount(): Int {
        return filteredChats.size
    }

    /**
     * Use this whenever MainActivity receives a new list
     * from the database.
     */
    @SuppressLint("NotifyDataSetChanged")
    fun setChats(chats: List<DeletedMessage>) {
        val groupedChats =
            collapseChatsBySender(chats)

        allChats = groupedChats
        filteredChats = groupedChats

        notifyDataSetChanged()
    }

    /**
     * Kept for compatibility if MainActivity currently calls updateData().
     */
    fun updateData(newChats: List<DeletedMessage>) {
        setChats(newChats)
    }

    /**
     * Filters the already-grouped chat list.
     */
    @SuppressLint("NotifyDataSetChanged")
    fun filter(query: String) {
        val searchText =
            query.trim()

        filteredChats =
            if (searchText.isBlank()) {
                allChats
            } else {
                allChats.filter { chat ->
                    chat.senderName.contains(
                        searchText,
                        ignoreCase = true
                    ) ||
                            chat.messageText.contains(
                                searchText,
                                ignoreCase = true
                            )
                }
            }

        notifyDataSetChanged()
    }

    /**
     * Combines entries such as:
     *
     * Group name (2 messages)
     * Group name (3 messages)
     * Group name (4 messages)
     *
     * into one row:
     *
     * Group name
     *
     * The most recent message becomes the preview.
     */
    private fun collapseChatsBySender(
        chats: List<DeletedMessage>
    ): List<DeletedMessage> {

        return chats
            .groupBy { chat ->
                WhatsAppChatNormalizer.normalize(chat.senderName)
                    .lowercase(Locale.ROOT)
            }
            .mapNotNull { (_, senderMessages) ->

                val latestMessage =
                    senderMessages.maxByOrNull {
                        it.timestamp
                    } ?: return@mapNotNull null

                latestMessage.copy(
                    senderName = WhatsAppChatNormalizer.normalize(
                        latestMessage.senderName
                    )
                )
            }
            .sortedByDescending {
                it.timestamp
            }
    }

    private fun formatTime(
        timestamp: Long
    ): String {
        return try {
            val formatter = SimpleDateFormat(
                "HH:mm",
                Locale.getDefault()
            )

            formatter.format(
                Date(timestamp)
            )
        } catch (_: Exception) {
            ""
        }
    }
}