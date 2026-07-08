package com.example.whatsapprecovery

import android.os.Bundle
import android.widget.CheckBox
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import android.widget.Toast

class VoiceMessagesActivity : AppCompatActivity() {

    private lateinit var messageAdapter: MessageAdapter
    private lateinit var recyclerView: RecyclerView
    private lateinit var cbShowUnDeletedVoice: CheckBox
    private var observationJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_messages)

        cbShowUnDeletedVoice = findViewById(R.id.cbShowUnDeletedVoice)
        recyclerView = findViewById(R.id.rvVoiceMessages)
        recyclerView.layoutManager = LinearLayoutManager(this)
        messageAdapter = MessageAdapter(emptyList()) { message ->
            showDeleteMessageDialog(message)
        }
        recyclerView.adapter = messageAdapter

        cbShowUnDeletedVoice.setOnCheckedChangeListener { _, _ ->
            startObservingVoiceMessages()
        }

        startObservingVoiceMessages()
    }

    private fun showDeleteMessageDialog(message: DeletedMessage) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete Voice Message")
            .setMessage("Are you sure you want to delete this recovered voice note?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val database = AppDatabase.getDatabase(applicationContext)
                    database.messageDao().deleteMessageById(message.id)
                    
                    message.mediaFilePath?.let { path ->
                        val file = File(path)
                        if (file.exists()) {
                            file.delete()
                        }
                    }

                    launch(Dispatchers.Main) {
                        Toast.makeText(this@VoiceMessagesActivity, "Voice note deleted", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startObservingVoiceMessages() {
        observationJob?.cancel()
        observationJob = lifecycleScope.launch {
            val database = AppDatabase.getDatabase(applicationContext)
            val voiceFlow = database.messageDao().getVoiceMessagesFlow(if (cbShowUnDeletedVoice.isChecked) 1 else 0)
            
            voiceFlow.collectLatest { messages ->
                messageAdapter.updateData(messages)
            }
        }
    }
}