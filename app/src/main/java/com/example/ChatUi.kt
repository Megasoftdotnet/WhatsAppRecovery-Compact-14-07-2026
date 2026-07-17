package com.example.whatsapprecovery

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
            val database =
                AppDatabase.getDatabase(applicationContext)

            database.messageDao()
                .getMessagesForChatFlow(
                    chatName = senderName,
                    includeAll = showAll
                )
                .collectLatest { messages ->

                    Log.d(
                        tag,
                        "Opening chat=$senderName, loaded=${messages.size}"
                    )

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

            // ✅ All 8 fields are passed completely with the correct names to prevent the "No value passed" error
            val sentMessage = DeletedMessage(
                id = 0, // Room auto-generates this automatically
                senderName = "$sender:",
                messageText = "🎙️ Voice message (Sent)",
                timestamp = System.currentTimeMillis(),
                messageType = "audioMessage", // 👈 This is the line that was missing and fixed the problem!
                mediaFilePath = filePath,
                isDeleted = false, // Passed as a Boolean to match the new Entity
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

    var onAvatarClick: ((String) -> Unit)? = null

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

        val ivAvatar: ImageView = view.findViewById(R.id.ivAvatar)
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

        bindAvatar(
            holder = holder,
            chatName = chat.senderName
        )

        holder.ivAvatar.setOnClickListener {
            onAvatarClick?.invoke(chat.senderName)
        }
        /*
        val customAvatarFile =
            ChatAvatarStore.getAvatarFile(
                context = holder.itemView.context,
                chatName = chat.senderName
            )

        if (customAvatarFile != null) {
            holder.ivAvatar.setImageURI(null)
            holder.ivAvatar.setImageURI(
                Uri.fromFile(customAvatarFile)
            )
        } else {
            holder.ivAvatar.setImageResource(
                R.drawable.ic_launcher_foreground
            )
        }

        holder.ivAvatar.setOnClickListener {
            onAvatarClick?.invoke(chat.senderName)
        }
        */
        /*
        val customAvatarFile =
            ChatAvatarStore.getAvatarFile(
                context = holder.itemView.context,
                chatName = chat.senderName
            )

        if (customAvatarFile != null) {
            holder.ivAvatar.setImageURI(
                Uri.fromFile(customAvatarFile)
            )
        } else {
            val contactPhotoUri =
                findContactPhotoUri(
                    context = holder.itemView.context,
                    contactName = chat.senderName
                )

            if (contactPhotoUri != null) {
                holder.ivAvatar.setImageURI(contactPhotoUri)
            } else {
                holder.ivAvatar.setImageResource(
                    R.drawable.ic_launcher_foreground
                )
            }
        }


        holder.ivAvatar.setOnClickListener {
            onAvatarClick?.invoke(chat.senderName)
        }

        val contactPhotoUri =
            findContactPhotoUri(
                context = holder.itemView.context,
                contactName = chat.senderName
            )

         */
        /*
        if (contactPhotoUri != null) {
            holder.ivAvatar.setImageURI(contactPhotoUri)
        } else {
            holder.ivAvatar.setImageResource(R.drawable.ic_launcher_foreground)
        }

        holder.ivAvatar.setImageResource(android.R.drawable.sym_def_app_icon)
        */

        holder.tvSenderName.text =
            chat.senderName

        val previewText =
            when (
                chat.messageType
                    .uppercase(Locale.ROOT)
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

    private fun bindAvatar(
        holder: SenderViewHolder,
        chatName: String
    ) {
        val context =
            holder.itemView.context

        val customAvatarFile =
            ChatAvatarStore.getAvatarFile(
                context = context,
                chatName = chatName
            )

        if (customAvatarFile != null) {
            holder.ivAvatar.setImageURI(null)
            holder.ivAvatar.setImageURI(
                Uri.fromFile(customAvatarFile)
            )
            return
        }

        val contactPhotoUri =
            findContactPhotoUri(
                context = context,
                contactName = chatName
            )

        if (contactPhotoUri != null) {
            holder.ivAvatar.setImageURI(null)
            holder.ivAvatar.setImageURI(contactPhotoUri)
            return
        }

        holder.ivAvatar.setImageBitmap(
            createLetterAvatarBitmap(
                context = context,
                name = chatName
            )
        )
    }

    private fun createLetterAvatarBitmap(
        context: Context,
        name: String
    ): Bitmap {
        val density =
            context.resources.displayMetrics.density

        val size =
            (48 * density).toInt()

        val bitmap =
            Bitmap.createBitmap(
                size,
                size,
                Bitmap.Config.ARGB_8888
            )

        val canvas =
            Canvas(bitmap)

        val backgroundPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(37, 211, 102)
            }

        canvas.drawCircle(
            size / 2f,
            size / 2f,
            size / 2f,
            backgroundPaint
        )

        val letter =
            getAvatarLetter(name)

        val textPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
                textSize = size * 0.45f
                typeface = Typeface.create(
                    Typeface.DEFAULT,
                    Typeface.BOLD
                )
            }

        val textY =
            size / 2f -
                    (
                            textPaint.descent() +
                                    textPaint.ascent()
                            ) / 2f

        canvas.drawText(
            letter,
            size / 2f,
            textY,
            textPaint
        )

        return bitmap
    }

    private fun findContactPhotoUri(
        context: Context,
        contactName: String
    ): Uri? {
        if (
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_CONTACTS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        val cleanName =
            WhatsAppChatNormalizer.normalize(contactName)
                .trim()

        if (cleanName.isBlank()) {
            return null
        }

        val projection =
            arrayOf(
                ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                ContactsContract.Contacts.PHOTO_URI
            )

        val selection =
            "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} LIKE ?"

        val selectionArgs =
            arrayOf("%$cleanName%")

        context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null
        )?.use { cursor ->

            val photoUriIndex =
                cursor.getColumnIndex(
                    ContactsContract.Contacts.PHOTO_URI
                )

            if (cursor.moveToFirst() && photoUriIndex >= 0) {
                val photoUri =
                    cursor.getString(photoUriIndex)

                if (!photoUri.isNullOrBlank()) {
                    return Uri.parse(photoUri)
                }
            }
        }

        return null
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

        val groupedChats: Map<String, List<DeletedMessage>> =
            chats.groupBy { chat: DeletedMessage ->
                getChatKeyForMessage(chat)
            }

        return groupedChats
            .mapNotNull { (_, senderMessages) ->

                val latestMessage =
                    senderMessages.maxByOrNull { message ->
                        message.timestamp
                    } ?: return@mapNotNull null

                latestMessage.copy(
                    senderName = getChatNameForMessage(latestMessage)
                )
            }
            .sortedByDescending { message ->
                message.timestamp
            }
    }


    private fun getChatNameForGrouping(
        message: DeletedMessage
    ): String {
        val groupNameFromText =
            extractGroupNameFromMessageText(message.messageText)

        val rawChatName =
            if (!groupNameFromText.isNullOrBlank()) {
                groupNameFromText
            } else {
                message.senderName
            }

        return cleanChatGroupName(
            WhatsAppChatNormalizer.normalize(rawChatName)
        )
    }

    private fun extractGroupNameFromMessageText(
        messageText: String
    ): String? {
        val cleanedText =
            removeInvisibleMarks(messageText).trim()

        val match =
            Regex("^\\[(.+?)]\\s*:")
                .find(cleanedText)
                ?: return null

        return cleanChatGroupName(match.groupValues[1])
    }

    private fun cleanChatGroupName(
        rawName: String
    ): String {
        return removeInvisibleMarks(rawName)
            .replace(
                Regex(
                    "\\(\\s*\\d+\\s+messages\\s*\\)",
                    RegexOption.IGNORE_CASE
                ),
                ""
            )
            .replace(
                Regex("\\(\\s*\\d+\\s+رسائل\\s*\\)"),
                ""
            )
            .trim()
    }

    private fun removeInvisibleMarks(
        text: String
    ): String {
        return text
            .replace("\u200E", "")
            .replace("\u200F", "")
            .replace("\u202A", "")
            .replace("\u202B", "")
            .replace("\u202C", "")
            .replace("\u202D", "")
            .replace("\u202E", "")
            .replace("\u2066", "")
            .replace("\u2067", "")
            .replace("\u2068", "")
            .replace("\u2069", "")
    }


    private fun getAvatarLetter(
        name: String
    ): String {
        val cleanName =
            WhatsAppChatNormalizer.normalize(name)
                .trim()

        if (cleanName.isBlank()) {
            return "?"
        }

        val firstUsefulChar =
            cleanName.firstOrNull { char ->
                char.isLetterOrDigit()
            }

        return firstUsefulChar
            ?.uppercaseChar()
            ?.toString()
            ?: "?"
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

    // 🌟 Audio playback engine
    private var mediaPlayer: MediaPlayer? = null
    private var currentlyPlayingPath: String? = null
    private var currentPlayingButton: ImageButton? = null
    private var currentPlaybackSpeed = 1.0f

    private val mainHandler =
        Handler(Looper.getMainLooper())

    private var progressRunnable: Runnable? = null

    private var currentWaveformView: VoiceWaveformView? = null

    private var currentDurationView: TextView? = null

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
        val message =
            messagesList[position]

        val outgoing =
            WhatsAppChatNormalizer.isOutgoing(message)

        Log.d(
            "MessageAdapter",
            "Text=${message.messageText}, " +
                    "Sender=${message.senderName}, " +
                    "Type=${message.messageType}, " +
                    "Path=${message.mediaFilePath}, " +
                    "Outgoing=$outgoing, " +
                    "Holder=${holder::class.java.simpleName}"
        )

        val sdf =
            SimpleDateFormat(
                "hh:mm a  dd/MM/yyyy",
                Locale.getDefault()
            )

        val formattedTime =
            sdf.format(Date(message.timestamp))

        val messageText =
            message.messageText.orEmpty()

        val messageType =
            message.messageType.orEmpty()

        val isVoiceCall =
            messageText.contains("voice call", ignoreCase = true) ||
                    messageText.contains("ongoing voice call", ignoreCase = true) ||
                    messageText.contains("مكالمة صوتية", ignoreCase = true)

        val isVideoCall =
            messageText.contains("video call", ignoreCase = true) ||
                    messageText.contains("ongoing video call", ignoreCase = true) ||
                    messageText.contains("مكالمة فيديو", ignoreCase = true)

        val isGif =
            messageType.equals("GIF", ignoreCase = true) ||
                    messageText.equals("GIF", ignoreCase = true) ||
                    messageText.contains("gif", ignoreCase = true) ||
                    messageText.contains("صورة متحركة", ignoreCase = true)

        val isSticker =
            messageType.equals("STICKER", ignoreCase = true) ||
                    messageText.equals("STICKER", ignoreCase = true) ||
                    messageText.contains("sticker", ignoreCase = true) ||
                    messageText.contains("ملصق", ignoreCase = true) ||
                    messageText.contains("ستيكر", ignoreCase = true)

        val isVoice =
            !isVoiceCall &&
                    (
                            messageType.equals("VOICE", ignoreCase = true) ||
                                    messageType.equals("AUDIO", ignoreCase = true) ||
                                    messageType.equals("audioMessage", ignoreCase = true) ||
                                    messageText.contains("voice message", ignoreCase = true) ||
                                    messageText.contains("audio", ignoreCase = true) ||
                                    messageText.contains("مقطع صوتي", ignoreCase = true) ||
                                    messageText.contains("رسالة صوتية", ignoreCase = true) ||
                                    messageText.contains("🎤") ||
                                    messageText.contains("🎙") ||
                                    messageText.contains("①")
                            )

        val isImage =
            messageType.equals("IMAGE", ignoreCase = true) ||
                    messageType.equals("PHOTO", ignoreCase = true) ||
                    messageText.contains("sent a photo", ignoreCase = true) ||
                    messageText.contains("sent an image", ignoreCase = true) ||
                    messageText.contains("photo", ignoreCase = true) ||
                    messageText.contains("image", ignoreCase = true) ||
                    messageText.contains("صورة", ignoreCase = true) ||
                    messageText.contains("📷")

        val isVideo =
            !isVideoCall &&
                    (
                            messageType.equals("VIDEO", ignoreCase = true) ||
                                    messageText.contains("sent a video", ignoreCase = true) ||
                                    messageText.contains("فيديو", ignoreCase = true) ||
                                    messageText.contains("مقطع فيديو", ignoreCase = true) ||
                                    messageText.contains("🎥")
                            )

        when (holder) {
            is ReceivedMessageHolder -> {
                applyMessageAlignment(
                    holder.rootMessageRow,
                    outgoing = false
                )

                holder.tvTime.text =
                    formattedTime

                holder.tvSenderName.visibility =
                    View.VISIBLE

                holder.tvSenderName.text =
                    message.senderName

                setupMessageContent(
                    isVoice = isVoice,
                    isImage = isImage,
                    isVideo = isVideo,
                    isGif = isGif,
                    isSticker = isSticker,
                    message = message,
                    tvMessage = holder.tvMessage,
                    layoutAudio = holder.layoutAudio,
                    btnPlay = holder.btnPlay,
                    btnSpeed = holder.btnSpeed,
                    ivMedia = holder.ivMedia,
                    voiceWaveform = holder.voiceWaveform,
                    tvVoiceDuration = holder.tvVoiceDuration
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

                holder.tvTime.text =
                    formattedTime

                setupMessageContent(
                    isVoice = isVoice,
                    isImage = isImage,
                    isVideo = isVideo,
                    isGif = isGif,
                    isSticker = isSticker,
                    message = message,
                    tvMessage = holder.tvMessage,
                    layoutAudio = holder.layoutAudio,
                    btnPlay = holder.btnPlay,
                    btnSpeed = holder.btnSpeed,
                    ivMedia = holder.ivMedia,
                    voiceWaveform = holder.voiceWaveform,
                    tvVoiceDuration = holder.tvVoiceDuration
                )

                holder.itemView.setOnLongClickListener {
                    onItemLongClick?.invoke(message)
                    true
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun setupMessageContent(
        isVoice: Boolean,
        isImage: Boolean,
        isVideo: Boolean,
        isGif: Boolean,
        isSticker: Boolean,
        message: DeletedMessage,
        tvMessage: TextView,
        layoutAudio: LinearLayout,
        btnPlay: ImageButton,
        btnSpeed: TextView,
        ivMedia: ImageView,
        voiceWaveform: VoiceWaveformView,
        tvVoiceDuration: TextView
    ) {
        tvMessage.visibility = View.GONE
        layoutAudio.visibility = View.GONE
        ivMedia.visibility = View.GONE

        tvMessage.autoLinkMask = 0
        tvMessage.linksClickable = false
        ivMedia.setOnClickListener(null)

        val mediaFile =
            message.mediaFilePath?.let { path ->
                File(path)
            }

        val hasValidMediaFile =
            mediaFile != null &&
                    mediaFile.exists() &&
                    mediaFile.length() > 0

        val isVisualMedia =
            isImage || isVideo || isGif || isSticker

        if (isGif) {
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = "🎞️ GIF"
        }

        if (isSticker) {
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = "✨ Sticker"
        }

        if (isVoice && !hasValidMediaFile) {
            ivMedia.visibility = View.GONE
            layoutAudio.visibility = View.GONE

            tvMessage.visibility = View.VISIBLE
            tvMessage.text =
                "🎙️ Voice file not available\n${message.messageText}"

            btnPlay.setImageResource(android.R.drawable.ic_media_play)

            return
        }

        if (isVoice) {
            layoutAudio.visibility = View.VISIBLE
            ivMedia.visibility = View.GONE
            tvMessage.visibility = View.GONE

            voiceWaveform.visibility = View.VISIBLE

            voiceWaveform.setSeed(
                message.mediaFilePath ?: message.messageText
            )

            if (
                mediaPlayer?.isPlaying == true &&
                currentlyPlayingPath == message.mediaFilePath
            ) {
                try {
                    val player =
                        mediaPlayer

                    if (player != null) {
                        val params =
                            player.playbackParams

                        params.speed =
                            currentPlaybackSpeed

                        player.playbackParams =
                            params
                    }
                } catch (exception: Exception) {
                    exception.printStackTrace()
                }
            }

            tvVoiceDuration.text =
                getAudioDurationText(message.mediaFilePath)

            val isThisVoicePlaying =
                !message.mediaFilePath.isNullOrBlank() &&
                        currentlyPlayingPath == message.mediaFilePath &&
                        mediaPlayer?.isPlaying == true

            if (isThisVoicePlaying) {
                btnPlay.setImageResource(android.R.drawable.ic_media_pause)
            } else {
                btnPlay.setImageResource(android.R.drawable.ic_media_play)
            }

            btnSpeed.text = "${currentPlaybackSpeed}x"

            btnSpeed.setOnClickListener {
                currentPlaybackSpeed =
                    when (currentPlaybackSpeed) {
                        1.0f -> 1.5f
                        1.5f -> 2.0f
                        2.0f -> 2.5f
                        2.5f -> 3.0f
                        else -> 1.0f
                    }

                btnSpeed.text = "${currentPlaybackSpeed}x"

                if (
                    mediaPlayer?.isPlaying == true &&
                    currentlyPlayingPath == message.mediaFilePath
                ) {
                    try {
                        val player =
                            mediaPlayer

                        if (player != null) {
                            player.playbackParams =
                                player.playbackParams.setSpeed(currentPlaybackSpeed)
                        }
                    } catch (exception: Exception) {
                        exception.printStackTrace()
                    }
                }
            }

            btnPlay.setOnClickListener {
                playAudio(
                    path = message.mediaFilePath,
                    btnPlay = btnPlay,
                    voiceWaveform = voiceWaveform,
                    tvVoiceDuration = tvVoiceDuration
                )
            }

            return
        }

        if (isVisualMedia && hasValidMediaFile) {
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = message.messageText

            tvMessage.autoLinkMask =
                android.text.util.Linkify.WEB_URLS

            tvMessage.linksClickable = true
            tvMessage.setLinkTextColor("#18FFFF".toColorInt())

            ivMedia.visibility = View.VISIBLE
            layoutAudio.visibility = View.GONE

            com.bumptech.glide.Glide
                .with(ivMedia.context)
                .load(mediaFile)
                .into(ivMedia)

            ivMedia.setOnClickListener {
                try {
                    val contentUri: Uri =
                        FileProvider.getUriForFile(
                            ivMedia.context,
                            "${ivMedia.context.packageName}.fileprovider",
                            mediaFile
                        )

                    val intent =
                        Intent(Intent.ACTION_VIEW)

                    if (isVideo) {
                        intent.setDataAndType(contentUri, "video/*")
                    } else {
                        intent.setDataAndType(contentUri, "image/*")
                    }

                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    ivMedia.context.startActivity(intent)

                } catch (exception: Exception) {
                    Toast.makeText(
                        ivMedia.context,
                        "No app found to open this file, or the file is corrupted",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            return
        }

        if (isVideo) {
            ivMedia.visibility = View.GONE
            layoutAudio.visibility = View.GONE

            tvMessage.visibility = View.VISIBLE
            tvMessage.text =
                "🎥 Video file not available\n${message.messageText}"

            return
        }

        if (isImage) {
            ivMedia.visibility = View.GONE
            layoutAudio.visibility = View.GONE

            tvMessage.visibility = View.VISIBLE
            tvMessage.text =
                "📷 Image file not available\n${message.messageText}"

            return
        }

        if (isGif) {
            ivMedia.visibility = View.GONE
            layoutAudio.visibility = View.GONE

            tvMessage.visibility = View.VISIBLE
            tvMessage.text =
                "🎞️ GIF file not available\n${message.messageText}"

            return
        }

        if (isSticker) {
            ivMedia.visibility = View.GONE
            layoutAudio.visibility = View.GONE

            tvMessage.visibility = View.VISIBLE
            tvMessage.text =
                "✨ Sticker file not available\n${message.messageText}"

            return
        }

        ivMedia.visibility = View.GONE
        layoutAudio.visibility = View.GONE

        tvMessage.visibility = View.VISIBLE
        tvMessage.text = message.messageText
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

    private fun playAudio(
        path: String?,
        btnPlay: ImageButton,
        voiceWaveform: VoiceWaveformView,
        tvVoiceDuration: TextView
    ) {
        val audioFile =
            path?.let {
                File(it)
            }

        if (
            audioFile == null ||
            !audioFile.exists() ||
            audioFile.length() <= 0
        ) {
            currentlyPlayingPath = null

            stopProgressUpdater()

            mediaPlayer?.release()
            mediaPlayer = null

            btnPlay.setImageResource(android.R.drawable.ic_media_play)
            voiceWaveform.setProgress(0f)
            tvVoiceDuration.text = "0:00"

            Toast.makeText(
                btnPlay.context,
                "❌ The path is missing or the file was deleted!",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        if (
            currentlyPlayingPath == path &&
            mediaPlayer?.isPlaying == true
        ) {
            mediaPlayer?.pause()
            btnPlay.setImageResource(android.R.drawable.ic_media_play)
            stopProgressUpdater()
            return
        }

        mediaPlayer?.release()
        mediaPlayer = null
        currentPlayingButton?.setImageResource(android.R.drawable.ic_media_play)

        val player =
            MediaPlayer()

        try {
            player.setDataSource(audioFile.absolutePath)
            player.prepare()

            player.playbackParams =
                player.playbackParams.setSpeed(currentPlaybackSpeed)

            player.start()

            mediaPlayer =
                player

            currentlyPlayingPath =
                path

            currentPlayingButton =
                btnPlay

            currentWaveformView =
                voiceWaveform

            currentDurationView =
                tvVoiceDuration

            btnPlay.setImageResource(android.R.drawable.ic_media_pause)

            startProgressUpdater(
                player = player,
                voiceWaveform = voiceWaveform,
                tvVoiceDuration = tvVoiceDuration
            )

            player.setOnCompletionListener {
                stopProgressUpdater()

                voiceWaveform.setProgress(0f)
                tvVoiceDuration.text =
                    formatDuration(player.duration)

                btnPlay.setImageResource(android.R.drawable.ic_media_play)

                currentlyPlayingPath = null
                currentPlayingButton = null

                player.release()

                if (mediaPlayer == player) {
                    mediaPlayer = null
                }
            }

        } catch (exception: Exception) {
            player.release()

            mediaPlayer = null
            currentlyPlayingPath = null

            btnPlay.setImageResource(android.R.drawable.ic_media_play)
            voiceWaveform.setProgress(0f)

            Toast.makeText(
                btnPlay.context,
                "Could not play this voice file",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun startProgressUpdater(
        player: MediaPlayer,
        voiceWaveform: VoiceWaveformView,
        tvVoiceDuration: TextView
    ) {
        stopProgressUpdater()

        progressRunnable =
            object : Runnable {
                override fun run() {
                    if (
                        mediaPlayer == player &&
                        player.duration > 0
                    ) {
                        val progress =
                            player.currentPosition.toFloat() /
                                    player.duration.toFloat()

                        voiceWaveform.setProgress(progress)

                        val remaining =
                            player.duration - player.currentPosition

                        tvVoiceDuration.text =
                            formatDuration(remaining)
                    }

                    mainHandler.postDelayed(
                        this,
                        250L
                    )
                }
            }

        mainHandler.post(progressRunnable!!)
    }

    private fun stopProgressUpdater() {
        progressRunnable?.let { runnable ->
            mainHandler.removeCallbacks(runnable)
        }

        progressRunnable = null
    }

    private fun getAudioDurationText(
        path: String?
    ): String {
        if (path.isNullOrBlank()) {
            return "0:00"
        }

        return try {
            val retriever =
                MediaMetadataRetriever()

            retriever.setDataSource(path)

            val durationMs =
                retriever
                    .extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION
                    )
                    ?.toLongOrNull()
                    ?: 0L

            retriever.release()

            formatDuration(durationMs.toInt())

        } catch (_: Exception) {
            "0:00"
        }
    }

    private fun formatDuration(
        durationMs: Int
    ): String {
        val totalSeconds =
            durationMs / 1000

        val minutes =
            totalSeconds / 60

        val seconds =
            totalSeconds % 60

        return "%d:%02d".format(
            minutes,
            seconds
        )
    }

    override fun getItemCount(): Int = messagesList.size
    fun updateData(newMessages: List<DeletedMessage>) {
        messagesList = newMessages
        notifyDataSetChanged()
    }

    fun stopPlayer() {
        stopProgressUpdater()

        mediaPlayer?.release()
        mediaPlayer = null

        currentlyPlayingPath = null
        currentPlayingButton = null
        currentWaveformView = null
        currentDurationView = null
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

        val voiceWaveform: VoiceWaveformView =
            itemView.findViewById(R.id.voiceWaveform)

        val tvVoiceDuration: TextView =
            itemView.findViewById(R.id.tvVoiceDuration)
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

        val voiceWaveform: VoiceWaveformView =
            itemView.findViewById(R.id.voiceWaveform)

        val tvVoiceDuration: TextView =
            itemView.findViewById(R.id.tvVoiceDuration)
    }

}

/*
 * ============================================================
 * Source file before compacting: ChatGrouping.kt
 * ============================================================
 */

fun getChatNameForMessage(
    message: DeletedMessage
): String {
    val groupNameFromText =
        extractGroupNameFromMessageText(message.messageText)

    val rawChatName =
        if (!groupNameFromText.isNullOrBlank()) {
            groupNameFromText
        } else {
            message.senderName
        }

    return cleanChatGroupName(
        WhatsAppChatNormalizer.normalize(rawChatName)
    )
}

fun getChatKeyForMessage(
    message: DeletedMessage
): String {
    return getChatNameForMessage(message)
        .lowercase(Locale.ROOT)
}

fun getChatKeyForRawName(
    rawName: String
): String {
    return cleanChatGroupName(
        WhatsAppChatNormalizer.normalize(rawName)
    ).lowercase(Locale.ROOT)
}

private fun extractGroupNameFromMessageText(
    messageText: String
): String? {
    val cleanedText =
        removeInvisibleMarks(messageText).trim()

    val match =
        Regex("^\\[(.*?)]\\s*:")
            .find(cleanedText)
            ?: return null

    return cleanChatGroupName(match.groupValues[1])
}

private fun cleanChatGroupName(
    rawName: String
): String {
    return removeInvisibleMarks(rawName)
        .replace(
            Regex(
                "\\(\\s*\\d+\\s+messages\\s*\\)",
                RegexOption.IGNORE_CASE
            ),
            ""
        )
        .replace(
            Regex(
                "\\(\\s*messages\\s+\\d+\\s*\\)",
                RegexOption.IGNORE_CASE
            ),
            ""
        )
        .replace(
            Regex("\\(\\s*\\d+\\s+رسائل\\s*\\)"),
            ""
        )
        .replace(
            Regex("\\s+"),
            " "
        )
        .trim()
}

private fun removeInvisibleMarks(
    text: String
): String {
    return text.replace(
        Regex("[\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]"),
        ""
    )
}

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