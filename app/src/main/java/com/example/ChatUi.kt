package com.example.whatsapprecovery

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.toColorInt
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/*
 * ============================================================
 * Source file before compacting: ChatDetailActivity.kt
 * ============================================================
 */

class ChatDetailActivity : AppCompatActivity() {

    private val tag = "ChatUI"
    private lateinit var messageAdapter: MessageAdapter
    private lateinit var recyclerView: RecyclerView
    private lateinit var tvChatTitle: TextView
    private lateinit var etMessageInput: EditText
    private lateinit var btnSendText: ImageButton
    private lateinit var btnRecordVoice: ImageButton

    private var mediaRecorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var recordingStartTime: Long = 0
    private val recordAudioRequestCode = 101

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat_detail)

        val senderName = intent.getStringExtra("SENDER_NAME") ?: "Chat"
        val showAll = if (intent.getBooleanExtra("SHOW_ALL", true)) 1 else 0
        
        tvChatTitle = findViewById(R.id.tvChatTitle)
        tvChatTitle.text = "Chat: $senderName"

        etMessageInput = findViewById(R.id.etMessageInput)
        btnSendText = findViewById(R.id.btnSendText)
        btnRecordVoice = findViewById(R.id.btnRecordVoice)

        Log.d(tag, "Text=$senderName, ")

        btnSendText.setOnClickListener {
            val text = etMessageInput.text.toString().trim()
            if (text.isNotEmpty()) {
                openWhatsAppChat(senderName, text)
                etMessageInput.text.clear()
            }
        }

        btnRecordVoice.setOnTouchListener { _, event ->
            val senderName = intent.getStringExtra("SENDER_NAME") ?: "Chat"
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (checkPermissions()) {
                        startRecording()
                        recordingStartTime = System.currentTimeMillis()
                        Toast.makeText(this, "Recording started...", Toast.LENGTH_SHORT).show()
                        btnRecordVoice.setColorFilter(ContextCompat.getColor(this, android.R.color.holo_green_dark))
                    } else {
                        requestPermissions()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val recordingDuration = System.currentTimeMillis() - recordingStartTime
                    btnRecordVoice.setColorFilter(ContextCompat.getColor(this, android.R.color.holo_red_dark))
                    
                    if (recordingDuration < 1000) {
                        stopRecording()
                        audioFile?.delete()
                        Toast.makeText(this, "Recording too short", Toast.LENGTH_SHORT).show()
                    } else {
                        stopRecording()
                        if (audioFile != null && audioFile!!.exists()) {
                            saveSentVoiceToDatabase(senderName, audioFile!!.absolutePath)
                            shareToWhatsApp(audioFile!!)
                        }
                    }
                }
            }
            true
        }
        
        recyclerView = findViewById(R.id.rvChatMessages)
        recyclerView.layoutManager = LinearLayoutManager(this)
        messageAdapter = MessageAdapter(emptyList()) { message ->
            showDeleteMessageDialog(message)
        }
        recyclerView.adapter = messageAdapter

        lifecycleScope.launch {
            val database = AppDatabase.getDatabase(applicationContext)
            database.messageDao().getMessagesForSenderFlow(senderName, showAll).collectLatest { messages ->
                messageAdapter.updateData(messages)
                if (messages.isNotEmpty()) {
                    recyclerView.scrollToPosition(messages.size - 1)
                }
            }
        }
    }

    private fun showDeleteMessageDialog(message: DeletedMessage) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete Message")
            .setMessage("Are you sure you want to delete this recovered item?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val database = AppDatabase.getDatabase(applicationContext)
                    database.messageDao().deleteMessageById(message.id)
                    
                    // Also delete the physical file if it exists
                    message.mediaFilePath?.let { path ->
                        val file = File(path)
                        if (file.exists()) {
                            file.delete()
                        }
                    }

                    launch(Dispatchers.Main) {
                        Toast.makeText(this@ChatDetailActivity, "Item deleted", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun checkPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), recordAudioRequestCode)
    }

    private fun startRecording() {
        try {
            val outputDir = File(getExternalFilesDir(null), "RecoveredMedia/SentVoices")
            if (!outputDir.exists()) outputDir.mkdirs()
            
            audioFile = File(outputDir, "VOICE_${System.currentTimeMillis()}.m4a")
            
            mediaRecorder = MediaRecorder(this).apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setOutputFile(audioFile?.absolutePath)
                prepare()
                start()
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Recording failed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopRecording() {
        try {
            mediaRecorder?.apply {
                stop()
                release()
            }
            mediaRecorder = null
        } catch (_: Exception) {
            mediaRecorder = null
        }
    }

    private fun saveSentVoiceToDatabase(sender: String, filePath: String) {
        lifecycleScope.launch {
            val database = AppDatabase.getDatabase(applicationContext)

            // âœ… ØªÙ… ØªÙ…Ø±ÙŠØ± Ø§Ù„Ù€ 8 Ø­Ù‚ÙˆÙ„ Ø¨Ø§Ù„ÙƒØ§Ù…Ù„ ÙˆØ¨Ø§Ù„Ø£Ø³Ù…Ø§Ø¡ Ø§Ù„ØµØ­ÙŠØ­Ø© Ù„Ù…Ù†Ø¹ Ø®Ø·Ø£ Ø§Ù„Ù€ No value passed
            val sentMessage = DeletedMessage(
                id = 0, // Ø§Ù„Ù€ Room Ø¨ØªØ¹Ù…Ù„Ù‘Ù‡ Auto-generate ØªÙ„Ù‚Ø§Ø¦ÙŠØ§Ù‹
                senderName = "$sender:Me",
                messageText = "ðŸŽ™ï¸ Voice message (Sent)",
                timestamp = System.currentTimeMillis(),
                messageType = "audioMessage", // ðŸ‘ˆ Ù‡ÙŠØ¯Ø§ Ù‡Ùˆ Ø§Ù„Ø³Ø·Ø± Ø§Ù„Ù„ÙŠ ÙƒØ§Ù† Ù†Ø§Ù‚Øµ ÙˆØ­Ù„Ù‘ Ø§Ù„Ù…Ø´ÙƒÙ„Ø©!
                mediaFilePath = filePath,
                isDeleted = false, // Ù…Ù…Ø±Ù‚Ø© ÙƒÙ€ Boolean Ù…Ø·Ø§Ø¨Ù‚Ø§Ù‹ Ù„Ù„Ù€ Entity Ø§Ù„Ø¬Ø¯ÙŠØ¯
                isViewOnce = false
            )
            database.messageDao().insertMessage(sentMessage)
        }
    }

    private fun shareToWhatsApp(file: File) {
        try {
            val contentUri: Uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND)
            shareIntent.type = "audio/*" 
            shareIntent.putExtra(Intent.EXTRA_STREAM, contentUri)
            shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            
            val whatsappInstalled = isPackageInstalled("com.whatsapp")
            val whatsappBusinessInstalled = isPackageInstalled("com.whatsapp.w4b")

            if (whatsappInstalled) {
                shareIntent.`package` = "com.whatsapp"
                startActivity(shareIntent)
            } else if (whatsappBusinessInstalled) {
                shareIntent.`package` = "com.whatsapp.w4b"
                startActivity(shareIntent)
            } else {
                startActivity(Intent.createChooser(shareIntent, "Send Voice Note"))
            }
        } catch (e: Exception) {
            // Ultimate fallback: open chooser without package restriction
            try {
                val contentUri: Uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                val shareIntent = Intent(Intent.ACTION_SEND)
                shareIntent.type = "audio/*"
                shareIntent.putExtra(Intent.EXTRA_STREAM, contentUri)
                shareIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(shareIntent, "Send Voice Note"))
            } catch (e2: Exception) {
                Toast.makeText(this, "Could not open WhatsApp: ${e2.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun openWhatsAppChat(name: String, message: String) {
        val finalMessage = message.ifEmpty { "Hi $name, " }
        try {
            val intent = Intent(Intent.ACTION_VIEW)
            intent.data = "whatsapp://send?text=${URLEncoder.encode(finalMessage, "UTF-8")}".toUri()
            intent.`package` = "com.whatsapp"
            startActivity(intent)
        } catch (_: Exception) {
            try {
                val intent = Intent(Intent.ACTION_VIEW)
                intent.data = "whatsapp://send?text=${URLEncoder.encode(finalMessage, "UTF-8")}".toUri()
                intent.`package` = "com.whatsapp.w4b"
                startActivity(intent)
            } catch (_: Exception) {
                // If package intent fails, use generic intent
                try {
                    val intent = Intent(Intent.ACTION_VIEW)
                    intent.data = "https://api.whatsapp.com/send?text=${URLEncoder.encode(finalMessage, "UTF-8")}".toUri()
                    startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(this, "WhatsApp is not installed.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

/*
 * ============================================================
 * Source file before compacting: SenderAdapter.kt
 * ============================================================
 */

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
                    .uppercase(Locale.ROOT)
            ) {
                "VOICE", "AUDIO" -> {
                    "ðŸŽ™ï¸ Voice message"
                }

                "IMAGE" -> {
                    if (chat.messageText.contains("Sticker", ignoreCase = true) ||
                        chat.messageText.contains("Ù…Ù„ØµÙ‚", ignoreCase = true)) {
                        "âœ¨ Sticker"
                    } else {
                        "ðŸ–¼ï¸ Photo"
                    }
                }

                "VIDEO" -> {
                    "ðŸ“¹ Video"
                }

                "GIF" -> {
                    "ðŸŽžï¸ GIF"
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

/*
 * ============================================================
 * Source file before compacting: MessageAdapter.kt
 * ============================================================
 */

class MessageAdapter(
    private var messagesList: List<DeletedMessage>,
    private val onItemLongClick: ((DeletedMessage) -> Unit)? = null
) :
    RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val viewTypeReceived = 1
    private val viewTypeSent = 2

    // ðŸŒŸ Ù…Ø­Ø±Ùƒ ØªØ´ØºÙŠÙ„ Ø§Ù„ØµÙˆØª
    private var mediaPlayer: MediaPlayer? = null
    private var currentlyPlayingPath: String? = null
    private var currentPlayingButton: ImageButton? = null
    private var currentPlaybackSpeed = 1.0f

    override fun getItemViewType(position: Int): Int {
        val message = messagesList[position]
        return if (WhatsAppChatNormalizer.isOutgoing(message)) viewTypeSent else viewTypeReceived
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == viewTypeSent) {
            val view =
                LayoutInflater.from(parent.context).inflate(R.layout.item_chat_right, parent, false)
            SentMessageHolder(view)
        } else {
            val view =
                LayoutInflater.from(parent.context).inflate(R.layout.item_chat_left, parent, false)
            ReceivedMessageHolder(view)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int
    ) {
        val message = messagesList[position]

        val outgoing =
            WhatsAppChatNormalizer.isOutgoing(message)

        Log.d(
            "MessageAdapter",
            "Text=${message.messageText}, " +
                    "Sender=${message.senderName}, " +
                    "Outgoing=$outgoing, " +
                    "Holder=${holder::class.java.simpleName}"
        )

        val sdf = SimpleDateFormat(
            "hh:mm a  dd/MM/yyyy",
            Locale.getDefault()
        )

        val formattedTime =
            sdf.format(Date(message.timestamp))

        val isVoice =
            message.messageType.equals(
                "VOICE",
                ignoreCase = true
            ) ||
                    message.messageText.contains(
                        "Voice message",
                        ignoreCase = true
                    ) ||
                    message.messageText.contains(
                        "Ù…Ù‚Ø·Ø¹ ØµÙˆØªÙŠ",
                        ignoreCase = true
                    )

        val isImage =
            message.messageType.equals("IMAGE", ignoreCase = true) ||
                    message.messageType.equals("PHOTO", ignoreCase = true) ||
                    message.messageText.contains("photo", ignoreCase = true) ||
                    message.messageText.contains("image", ignoreCase = true) ||
                    message.messageText.contains("sent a photo", ignoreCase = true) ||
                    message.messageText.contains("sent an image", ignoreCase = true) ||
                    message.messageText.contains("ØµÙˆØ±Ø©", ignoreCase = true) ||
                    message.messageText.contains("ðŸ“·")

        val isVideo =
            message.messageType.equals("VIDEO", ignoreCase = true) ||
                    message.messageText.contains("video", ignoreCase = true) ||
                    message.messageText.contains("sent a video", ignoreCase = true) ||
                    message.messageText.contains("ÙÙŠØ¯ÙŠÙˆ", ignoreCase = true) ||
                    message.messageText.contains("ðŸŽ¥")

        when (holder) {
            is ReceivedMessageHolder -> {
                applyMessageAlignment(
                    holder.rootMessageRow,
                    outgoing = false
                )

                holder.tvTime.text = formattedTime
                holder.tvSenderName.visibility = View.VISIBLE
                holder.tvSenderName.text = message.senderName

                setupMessageContent(
                    isVoice = isVoice,
                    isImage = isImage,
                    isVideo = isVideo,
                    message = message,
                    tvMessage = holder.tvMessage,
                    layoutAudio = holder.layoutAudio,
                    btnPlay = holder.btnPlay,
                    btnSpeed = holder.btnSpeed,
                    ivMedia = holder.ivMedia
                )

                holder.itemView.setOnLongClickListener {
                    onItemLongClick?.invoke(message)
                    true
                }
            }

            is SentMessageHolder -> {
                applyMessageAlignment(
                    holder.rootMessageRow,
                    outgoing = true
                )

                holder.tvTime.text = formattedTime

                setupMessageContent(
                    isVoice = isVoice,
                    isImage = isImage,
                    isVideo = isVideo,
                    message = message,
                    tvMessage = holder.tvMessage,
                    layoutAudio = holder.layoutAudio,
                    btnPlay = holder.btnPlay,
                    btnSpeed = holder.btnSpeed,
                    ivMedia = holder.ivMedia
                )

                holder.itemView.setOnLongClickListener {
                    onItemLongClick?.invoke(message)
                    true
                }
            }
        }
    }

    // ðŸŽ›ï¸ Ø¯Ø§Ù„Ø© Ø§Ù„ØªØ­ÙƒÙ… Ø§Ù„Ø´Ø§Ù…Ù„Ø© (Ù„Ù„Ù†ØµÙˆØµØŒ Ø§Ù„ØµÙˆØªÙŠØ§ØªØŒ ÙˆØ§Ù„ØµÙˆØ±)
// ðŸŽ›ï¸ Ø¯Ø§Ù„Ø© Ø§Ù„ØªØ­ÙƒÙ… Ø§Ù„Ø´Ø§Ù…Ù„Ø© (Ø§Ù„Ù…ØµØ­Ø­Ø© Ù„Ø¹Ø±Ø¶ Ø§Ù„ØµÙˆØ± ÙˆØ§Ù„ÙÙˆÙŠØ³Ø§Øª Ø¨Ø¯ÙˆÙ† Ø§Ø®ØªÙØ§Ø¡)
// ðŸŽ›ï¸ Ø¯Ø§Ù„Ø© Ø§Ù„ØªØ­ÙƒÙ… Ø§Ù„Ø´Ø§Ù…Ù„Ø© (Ù„Ù„Ù†ØµÙˆØµØŒ Ø§Ù„ØµÙˆØªÙŠØ§ØªØŒ Ø§Ù„ØµÙˆØ±ØŒ Ø§Ù„ÙÙŠØ¯ÙŠÙˆÙ‡Ø§Øª)
    private fun setupMessageContent(
        isVoice: Boolean,
        isImage: Boolean,
        isVideo: Boolean,
        message: DeletedMessage,
        tvMessage: TextView,
        layoutAudio: LinearLayout,
        btnPlay: ImageButton,
        btnSpeed: TextView,
        ivMedia: ImageView
    ) {
        tvMessage.visibility = View.GONE
        layoutAudio.visibility = View.GONE
        ivMedia.visibility = View.GONE

        if (isVoice) {
            // ... (ÙƒÙˆØ¯ Ø§Ù„ØµÙˆØªÙŠØ§Øª ÙƒÙ…Ø§ Ù‡Ùˆ Ø¨Ø¯ÙˆÙ† ØªØºÙŠÙŠØ±)
            layoutAudio.visibility = View.VISIBLE
            if (currentlyPlayingPath == message.mediaFilePath) {
                btnPlay.setImageResource(android.R.drawable.ic_media_pause)
            } else {
                btnPlay.setImageResource(android.R.drawable.ic_media_play)
            }
            @SuppressLint("SetTextI18n")
        btnSpeed.text = "${currentPlaybackSpeed}x"
            btnSpeed.setOnClickListener {
                currentPlaybackSpeed = when (currentPlaybackSpeed) {
                    1.0f -> 1.5f
                    1.5f -> 2.0f
                    else -> 1.0f
                }
                @SuppressLint("SetTextI18n")
                btnSpeed.text = "${currentPlaybackSpeed}x"
                if (mediaPlayer?.isPlaying == true && currentlyPlayingPath == message.mediaFilePath) {
                    try {
                        mediaPlayer?.playbackParams =
                            mediaPlayer?.playbackParams!!.setSpeed(currentPlaybackSpeed)
                    } catch (e: Exception) {
                        e.printStackTrace()
                    }
                }
            }
            btnPlay.setOnClickListener { playAudio(message.mediaFilePath, btnPlay) }

        } else if (isImage || isVideo) {
            // ðŸ–¼ï¸ Ù…Ø³Ø§Ø± Ø§Ù„ØµÙˆØ±ØŒ Ø§Ù„Ù€ GIFØŒ ÙˆØ§Ù„ÙÙŠØ¯ÙŠÙˆ
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = message.messageText

            // ðŸ”— Enable links in media captions
            tvMessage.autoLinkMask = android.text.util.Linkify.WEB_URLS
            tvMessage.linksClickable = true
            tvMessage.setLinkTextColor("#18FFFF".toColorInt())

            val path = message.mediaFilePath
            if (path != null && File(path).exists()) {
                ivMedia.visibility = View.VISIBLE

                // ðŸš€ Ø§Ø³ØªØ®Ø¯Ø§Ù… Glide Ù„ØªØ­Ù…ÙŠÙ„ Ø§Ù„ØµÙˆØ±Ø©ØŒ ØªØ­Ø±ÙŠÙƒ Ø§Ù„Ù€ GIFØŒ ÙˆØ§Ø³ØªØ®Ø±Ø§Ø¬ ØµÙˆØ±Ø© Ù…ØµØºØ±Ø© Ù„Ù„ÙÙŠØ¯ÙŠÙˆ!
                com.bumptech.glide.Glide.with(ivMedia.context)
                    .load(File(path))
                    .into(ivMedia)

                // ðŸš€ Ø¨Ø±Ù…Ø¬Ø© Ø§Ù„Ø¶ØºØ·Ø© Ù„ÙØªØ­ Ø§Ù„ØµÙˆØ±Ø© Ø£Ùˆ Ø§Ù„ÙÙŠØ¯ÙŠÙˆ Ø¨Ø§Ù„Ø´Ø§Ø´Ø© Ø§Ù„ÙƒØ§Ù…Ù„Ø©
                ivMedia.setOnClickListener {
                    try {
                        val file = File(path)
                        val contentUri: Uri = FileProvider.getUriForFile(
                            ivMedia.context,
                            "${ivMedia.context.packageName}.fileprovider",
                            file
                        )

                        val intent = Intent(Intent.ACTION_VIEW)

                        if (isVideo) {
                            intent.setDataAndType(contentUri, "video/*")
                        } else {
                            intent.setDataAndType(contentUri, "image/*")
                        }

                        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        ivMedia.context.startActivity(intent)
                    } catch (_: Exception) {
                        Toast.makeText(
                            ivMedia.context,
                            "âŒ Ù„Ø§ ÙŠÙˆØ¬Ø¯ ØªØ·Ø¨ÙŠÙ‚ Ù„ÙØªØ­ Ù‡Ø°Ø§ Ø§Ù„Ù…Ù„Ù Ø£Ùˆ Ø§Ù„Ù…Ù„Ù Ù…Ø¹Ø·ÙˆØ¨",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } else {
                ivMedia.visibility = View.GONE
                tvMessage.text = "${message.messageText}\nâš ï¸ (Ø§Ù„Ù…Ù„Ù ØºÙŠØ± Ù…ØªÙˆÙØ± Ø¨Ø§Ù„Ø¬Ù‡Ø§Ø²)"
            }
        } else {
            // ðŸ’¬ Ù…Ø³Ø§Ø± Ø§Ù„Ù†ØµÙˆØµ Ø§Ù„Ø¹Ø§Ø¯ÙŠØ©
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = message.messageText

            // ðŸ”— Enable clicking links (Instagram, Facebook, etc.)
            tvMessage.autoLinkMask = android.text.util.Linkify.WEB_URLS
            tvMessage.linksClickable = true
            tvMessage.setLinkTextColor("#18FFFF".toColorInt())
        }
    }

    private fun applyMessageAlignment(
        row: LinearLayout,
        outgoing: Boolean
    ) {
        // The row must occupy the complete RecyclerView width.
        val params = row.layoutParams
        params.width = ViewGroup.LayoutParams.MATCH_PARENT
        row.layoutParams = params

        row.gravity = if (outgoing) {
            Gravity.END
        } else {
            Gravity.START
        }
    }

    private fun playAudio(path: String?, btnPlay: ImageButton) {
        val context = btnPlay.context
        if (path == null || path.trim().isEmpty() || !File(path).exists()) {
            Toast.makeText(
                context,
                "âŒ Ø§Ù„Ù…Ø³Ø§Ø± Ù…ÙÙ‚ÙˆØ¯ Ø£Ùˆ Ø§Ù„Ù…Ù„Ù Ù…Ø­Ø°ÙˆÙ!",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        try {
            if (mediaPlayer?.isPlaying == true) {
                mediaPlayer?.stop()
                mediaPlayer?.release()
                mediaPlayer = null
                currentPlayingButton?.setImageResource(android.R.drawable.ic_media_play)
                if (currentlyPlayingPath == path) {
                    currentlyPlayingPath = null
                    return
                }
            }
            mediaPlayer = MediaPlayer().apply {
                setDataSource(path)
                prepare()
                start()
                playbackParams = playbackParams.setSpeed(currentPlaybackSpeed)
            }
            btnPlay.setImageResource(android.R.drawable.ic_media_pause)
            currentlyPlayingPath = path
            currentPlayingButton = btnPlay
            mediaPlayer?.setOnCompletionListener {
                btnPlay.setImageResource(android.R.drawable.ic_media_play)
                currentlyPlayingPath = null
            }
            } catch (e: Exception) {
                Log.e("MessageAdapter", "Playback failed for path: $path", e)
                Toast.makeText(
                    context,
                    "âŒ ÙØ´Ù„ Ø§Ù„ØªØ´ØºÙŠÙ„: ${e.localizedMessage}",
                    Toast.LENGTH_LONG
                ).show()
            }
    }

    override fun getItemCount(): Int = messagesList.size
    fun updateData(newMessages: List<DeletedMessage>) {
        messagesList = newMessages
        notifyDataSetChanged()
    }

    fun stopPlayer() {
        mediaPlayer?.release()
        mediaPlayer = null
    }

    // ðŸŒŸ ViewHolders
    class ReceivedMessageHolder(
        itemView: View
    ) : RecyclerView.ViewHolder(itemView) {

        val rootMessageRow: LinearLayout =
            itemView.findViewById(R.id.rootMessageRow)

        val tvMessage: TextView =
            itemView.findViewById(R.id.tvMessageContent)

        val tvTime: TextView =
            itemView.findViewById(R.id.tvTime)

        val tvSenderName: TextView =
            itemView.findViewById(R.id.tvSenderName)

        val layoutAudio: LinearLayout =
            itemView.findViewById(R.id.layoutAudio)

        val btnPlay: ImageButton =
            itemView.findViewById(R.id.btnPlay)

        val btnSpeed: TextView =
            itemView.findViewById(R.id.btnSpeed)

        val ivMedia: ImageView =
            itemView.findViewById(R.id.ivMedia)
    }

    class SentMessageHolder(
        itemView: View
    ) : RecyclerView.ViewHolder(itemView) {

        val rootMessageRow: LinearLayout =
            itemView.findViewById(R.id.rootMessageRow)

        val tvMessage: TextView =
            itemView.findViewById(R.id.tvMessageContent)

        val tvTime: TextView =
            itemView.findViewById(R.id.tvTime)

        val layoutAudio: LinearLayout =
            itemView.findViewById(R.id.layoutAudio)

        val btnPlay: ImageButton =
            itemView.findViewById(R.id.btnPlay)

        val btnSpeed: TextView =
            itemView.findViewById(R.id.btnSpeed)

        val ivMedia: ImageView =
            itemView.findViewById(R.id.ivMedia)
    }
}

/*
 * ============================================================
 * Source file before compacting: ChatGrouping.kt
 * ============================================================
 */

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
                "${latest.messageText} â€¢ ${group.messages.size} messages"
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

