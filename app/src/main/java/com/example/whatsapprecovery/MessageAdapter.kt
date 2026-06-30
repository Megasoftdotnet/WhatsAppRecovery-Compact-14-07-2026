package com.example.whatsapprecovery

import android.media.MediaPlayer
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MessageAdapter(
    private var messagesList: List<DeletedMessage>,
    private val onItemLongClick: ((DeletedMessage) -> Unit)? = null
) :
    RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val VIEW_TYPE_RECEIVED = 1
    private val VIEW_TYPE_SENT = 2

    // 🌟 محرك تشغيل الصوت
    private var mediaPlayer: MediaPlayer? = null
    private var currentlyPlayingPath: String? = null
    private var currentPlayingButton: ImageButton? = null
    private var currentPlaybackSpeed = 1.0f

    override fun getItemViewType(position: Int): Int {
        val message = messagesList[position]
        return if (WhatsAppChatNormalizer.isOutgoing(message)) VIEW_TYPE_SENT else VIEW_TYPE_RECEIVED
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == VIEW_TYPE_SENT) {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_right, parent, false)
            SentMessageHolder(view)
        } else {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_chat_left, parent, false)
            ReceivedMessageHolder(view)
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val message = messagesList[position]

        val sdf = SimpleDateFormat("hh:mm a  dd/MM/yyyy", Locale.getDefault())
        val formattedTime = sdf.format(Date(message.timestamp))

        // 🌟 فحص نوع الرسالة بذكاء
// 🌟 فحص نوع الرسالة بذكاء
        val isVoice = message.messageType.equals("VOICE", ignoreCase = true) ||
                message.messageText.contains("Voice message", ignoreCase = true) ||
                message.messageText.contains("مقطع صوتي", ignoreCase = true)

        val isImage = message.messageType.equals("IMAGE", ignoreCase = true) ||
                message.messageType.equals("GIF", ignoreCase = true) ||
                message.messageText.contains("Photo", ignoreCase = true) ||
                message.messageText.contains("صورة", ignoreCase = true) ||
                message.messageText.contains("Sticker", ignoreCase = true) ||
                message.messageText.contains("ملصق", ignoreCase = true) ||
                message.messageText.contains("GIF", ignoreCase = true)

        val isVideo = message.messageType.equals("VIDEO", ignoreCase = true) ||
                message.messageText.contains("Video", ignoreCase = true) ||
                message.messageText.contains("فيديو", ignoreCase = true)

        if (holder is ReceivedMessageHolder) {
            holder.tvTime.text = formattedTime
            holder.tvSenderName.visibility = View.VISIBLE
            holder.tvSenderName.text = message.senderName
            setupMessageContent(isVoice, isImage, isVideo, message, holder.tvMessage, holder.layoutAudio, holder.btnPlay, holder.btnSpeed, holder.ivMedia)
            
            holder.itemView.setOnLongClickListener {
                onItemLongClick?.invoke(message)
                true
            }
        } else if (holder is SentMessageHolder) {
            holder.tvTime.text = formattedTime
            setupMessageContent(isVoice, isImage, isVideo, message, holder.tvMessage, holder.layoutAudio, holder.btnPlay, holder.btnSpeed, holder.ivMedia)
            
            holder.itemView.setOnLongClickListener {
                onItemLongClick?.invoke(message)
                true
            }
        }

    }

    // 🎛️ دالة التحكم الشاملة (للنصوص، الصوتيات، والصور)
// 🎛️ دالة التحكم الشاملة (المصححة لعرض الصور والفويسات بدون اختفاء)
// 🎛️ دالة التحكم الشاملة (للنصوص، الصوتيات، الصور، الفيديوهات)
    private fun setupMessageContent(isVoice: Boolean, isImage: Boolean, isVideo: Boolean, message: DeletedMessage, tvMessage: TextView, layoutAudio: LinearLayout, btnPlay: ImageButton, btnSpeed: TextView, ivMedia: ImageView) {
        tvMessage.visibility = View.GONE
        layoutAudio.visibility = View.GONE
        ivMedia.visibility = View.GONE

        if (isVoice) {
            // ... (كود الصوتيات كما هو بدون تغيير)
            layoutAudio.visibility = View.VISIBLE
            if (currentlyPlayingPath == message.mediaFilePath) {
                btnPlay.setImageResource(android.R.drawable.ic_media_pause)
            } else {
                btnPlay.setImageResource(android.R.drawable.ic_media_play)
            }
            btnSpeed.text = "${currentPlaybackSpeed}x"
            btnSpeed.setOnClickListener {
                currentPlaybackSpeed = when (currentPlaybackSpeed) {
                    1.0f -> 1.5f
                    1.5f -> 2.0f
                    else -> 1.0f
                }
                btnSpeed.text = "${currentPlaybackSpeed}x"
                if (mediaPlayer?.isPlaying == true && currentlyPlayingPath == message.mediaFilePath) {
                    try {
                        mediaPlayer?.playbackParams = mediaPlayer?.playbackParams!!.setSpeed(currentPlaybackSpeed)
                    } catch (e: Exception) { e.printStackTrace() }
                }
            }
            btnPlay.setOnClickListener { playAudio(message.mediaFilePath, btnPlay) }

        } else if (isImage || isVideo) {
            // 🖼️ مسار الصور، الـ GIF، والفيديو
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = message.messageText

            val path = message.mediaFilePath
            if (path != null && File(path).exists()) {
                ivMedia.visibility = View.VISIBLE

                // 🚀 استخدام Glide لتحميل الصورة، تحريك الـ GIF، واستخراج صورة مصغرة للفيديو!
                com.bumptech.glide.Glide.with(ivMedia.context)
                    .load(File(path))
                    .into(ivMedia)

                // 🚀 برمجة الضغطة لفتح الصورة أو الفيديو بالشاشة الكاملة
                ivMedia.setOnClickListener {
                    try {
                        val file = File(path)
                        val contentUri: Uri = FileProvider.getUriForFile(
                            ivMedia.context,
                            "${ivMedia.context.packageName}.fileprovider",
                            file
                        )

                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW)
                        
                        if (isVideo) {
                            intent.setDataAndType(contentUri, "video/*")
                        } else {
                            intent.setDataAndType(contentUri, "image/*")
                        }

                        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        ivMedia.context.startActivity(intent)
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(ivMedia.context, "❌ لا يوجد تطبيق لفتح هذا الملف أو الملف معطوب", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                ivMedia.visibility = View.GONE
                tvMessage.text = "${message.messageText}\n⚠️ (الملف غير متوفر بالجهاز)"
            }
        } else {
            // 💬 مسار النصوص العادية
            tvMessage.visibility = View.VISIBLE
            tvMessage.text = message.messageText
        }
    }

    private fun playAudio(path: String?, btnPlay: ImageButton) {
        val context = btnPlay.context
        if (path == null || path.trim().isEmpty() || !File(path).exists()) {
            android.widget.Toast.makeText(context, "❌ المسار مفقود أو الملف محذوف!", android.widget.Toast.LENGTH_LONG).show()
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
            android.widget.Toast.makeText(context, "❌ فشل التشغيل: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
            e.printStackTrace()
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

    // 🌟 ViewHolders
    class ReceivedMessageHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val tvMessage: TextView = itemView.findViewById(R.id.tvMessageContent)
        val tvTime: TextView = itemView.findViewById(R.id.tvTime)
        val tvSenderName: TextView = itemView.findViewById(R.id.tvSenderName)
        val layoutAudio: LinearLayout = itemView.findViewById(R.id.layoutAudio)
        val btnPlay: ImageButton = itemView.findViewById(R.id.btnPlay)
        val btnSpeed: TextView = itemView.findViewById(R.id.btnSpeed)
        val ivMedia: ImageView = itemView.findViewById(R.id.ivMedia) // 🚀 تم إضافة عارض الصور
    }

    class SentMessageHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val tvMessage: TextView = itemView.findViewById(R.id.tvMessageContent)
        val tvTime: TextView = itemView.findViewById(R.id.tvTime)
        val layoutAudio: LinearLayout = itemView.findViewById(R.id.layoutAudio)
        val btnPlay: ImageButton = itemView.findViewById(R.id.btnPlay)
        val btnSpeed: TextView = itemView.findViewById(R.id.btnSpeed)
        val ivMedia: ImageView = itemView.findViewById(R.id.ivMedia) // 🚀 تم إضافة عارض الصور
    }
}