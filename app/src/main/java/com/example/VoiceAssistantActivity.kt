package com.example.whatsapprecovery

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.material.switchmaterial.SwitchMaterial
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class VoiceAssistantActivity : AppCompatActivity() {

    private data class LanguageChoice(
        val label: String,
        val tag: String
    )

    private lateinit var tvAssistantStatus: TextView
    private lateinit var tvRecognizedCommand: TextView
    private lateinit var spinnerLanguage: Spinner
    private lateinit var switchReadNotifications: SwitchMaterial
    private lateinit var switchAutoSend: SwitchMaterial
    private lateinit var btnSpeakCommand: Button

    private var pendingContactQuery: String? = null
    private var pendingContactAction: ((ContactMatch) -> Unit)? = null
    private var player: ExoPlayer? = null

    private val languageChoices = listOf(
        LanguageChoice("Lebanese Arabic (ar-LB)", "ar-LB"),
        LanguageChoice("Arabic", "ar"),
        LanguageChoice("English", "en-US"),
        LanguageChoice("French", "fr-FR"),
        LanguageChoice("Phone language", Locale.getDefault().toLanguageTag())
    )

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        btnSpeakCommand.isEnabled = true
        if (result.resultCode != RESULT_OK) {
            showStatus("I did not receive a voice command.")
            return@registerForActivityResult
        }

        val results = result.data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            .orEmpty()
        val spokenText = results.firstOrNull().orEmpty().trim()

        if (spokenText.isBlank()) {
            showStatus("I could not understand the command.")
            return@registerForActivityResult
        }

        tvRecognizedCommand.text = spokenText
        executeCommand(VoiceCommandParser.parse(spokenText))
    }

    private val contactsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val query = pendingContactQuery
        val action = pendingContactAction
        pendingContactQuery = null
        pendingContactAction = null

        if (!granted || query.isNullOrBlank() || action == null) {
            showStatus("Contacts permission is required to select a WhatsApp contact.")
            return@registerForActivityResult
        }
        resolveContact(query, action)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_assistant)
        title = "Voice Assistant"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        tvAssistantStatus = findViewById(R.id.tvAssistantStatus)
        tvRecognizedCommand = findViewById(R.id.tvRecognizedCommand)
        spinnerLanguage = findViewById(R.id.spinnerVoiceLanguage)
        switchReadNotifications = findViewById(R.id.switchReadNotifications)
        switchAutoSend = findViewById(R.id.switchAutoSend)
        btnSpeakCommand = findViewById(R.id.btnSpeakCommand)

        findViewById<Button>(R.id.btnAssistantBack).setOnClickListener {
            finish()
        }

        val adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            languageChoices.map { it.label }
        ).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerLanguage.adapter = adapter

        val savedLanguage = VoiceAssistantSettings.recognitionLanguage(this)
        spinnerLanguage.setSelection(
            languageChoices.indexOfFirst { it.tag == savedLanguage }
                .takeIf { it >= 0 }
                ?: 0
        )
        spinnerLanguage.onItemSelectedListener = SimpleItemSelectedListener { position ->
            VoiceAssistantSettings.setRecognitionLanguage(
                this,
                languageChoices[position].tag
            )
        }

        switchReadNotifications.isChecked =
            VoiceAssistantSettings.readNotificationsAloud(this)
        switchReadNotifications.setOnCheckedChangeListener { _, enabled ->
            VoiceAssistantSettings.setReadNotificationsAloud(this, enabled)
            if (enabled && !isNotificationListenerEnabled()) {
                showStatus("Enable notification access so incoming WhatsApp messages can be read aloud.")
            }
        }

        switchAutoSend.isChecked =
            VoiceAssistantSettings.autoSendAfterConfirmation(this)
        switchAutoSend.setOnCheckedChangeListener { _, enabled ->
            VoiceAssistantSettings.setAutoSendAfterConfirmation(this, enabled)
            if (enabled && !AccessibilityAutomation.isServiceEnabled(this)) {
                showStatus("Enable the WhatsApp Recovery Accessibility service for automatic Send.")
            }
        }

        btnSpeakCommand.setOnClickListener {
            startSpeechRecognition()
        }

        findViewById<Button>(R.id.btnNotificationAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<Button>(R.id.btnAssistantAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        showStatus(
            "Ready. Try: فتحلي فيسبوك — بعت لمارونة انو رح اتأخر — شو بعتلي مارونة"
        )
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }

    private fun startSpeechRecognition() {
        val language = languageChoices[spinnerLanguage.selectedItemPosition].tag
        VoiceAssistantSettings.setRecognitionLanguage(this, language)

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                "Speak in Lebanese Arabic, Arabic, English, or French"
            )
        }

        try {
            btnSpeakCommand.isEnabled = false
            speechLauncher.launch(intent)
        } catch (_: Exception) {
            btnSpeakCommand.isEnabled = true
            showStatus("No speech-recognition service is installed on this phone.")
        }
    }

    private fun executeCommand(command: VoiceCommand) {
        when (command) {
            is VoiceCommand.OpenApp -> {
                if (AppOpener.open(this, command.appName)) {
                    speakAndShow("Opening ${command.appName}")
                } else {
                    speakAndShow("I could not find ${command.appName} on this phone.")
                }
            }

            is VoiceCommand.OpenChat -> {
                resolveContact(command.contactQuery) { contact ->
                    if (WhatsAppLauncher.openChat(this, contact)) {
                        speakAndShow("Opening the WhatsApp chat with ${contact.displayName}")
                    } else {
                        speakAndShow("I could not open WhatsApp for ${contact.displayName}.")
                    }
                }
            }

            is VoiceCommand.SendText -> {
                resolveContact(command.contactQuery) { contact ->
                    confirmTextMessage(contact, command.message)
                }
            }

            is VoiceCommand.ReadLatest -> {
                readLatestMessage(command.contactQuery)
            }

            is VoiceCommand.PlayLatestVoice -> {
                playLatestVoice(command.contactQuery)
            }

            is VoiceCommand.PrepareVoiceMessage -> {
                resolveContact(command.contactQuery) { contact ->
                    AlertDialog.Builder(this)
                        .setTitle("Open voice-message chat?")
                        .setMessage(
                            "Open ${contact.displayName}'s WhatsApp chat? " +
                                    "For safety, this version does not automatically hold WhatsApp's microphone button."
                        )
                        .setPositiveButton("Open chat") { _, _ ->
                            if (WhatsAppLauncher.openChat(this, contact)) {
                                AssistantSpeaker.speak(
                                    this,
                                    "Chat opened. Hold the WhatsApp microphone button to record."
                                )
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }

            is VoiceCommand.Unknown -> {
                speakAndShow(
                    "I did not recognize that command. Try opening an app, sending a text, reading the latest message, or playing the latest voice note."
                )
            }
        }
    }

    private fun confirmTextMessage(contact: ContactMatch, message: String) {
        AlertDialog.Builder(this)
            .setTitle("Confirm WhatsApp message")
            .setMessage("Send to ${contact.displayName}:\n\n$message")
            .setPositiveButton("Send") { _, _ ->
                val autoSend =
                    VoiceAssistantSettings.autoSendAfterConfirmation(this) &&
                            AccessibilityAutomation.isServiceEnabled(this)

                val opened = WhatsAppLauncher.openChat(
                    context = this,
                    contact = contact,
                    message = message,
                    autoSend = autoSend
                )

                if (!opened) {
                    speakAndShow("WhatsApp could not be opened.")
                } else if (autoSend) {
                    showStatus("Opening WhatsApp. The confirmed message will be sent automatically.")
                } else {
                    speakAndShow("The message is ready in WhatsApp. Tap Send to finish.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun resolveContact(
        query: String,
        action: (ContactMatch) -> Unit
    ) {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            pendingContactQuery = query
            pendingContactAction = action
            contactsPermissionLauncher.launch(Manifest.permission.READ_CONTACTS)
            return
        }

        showStatus("Looking for $query in your contacts…")
        lifecycleScope.launch {
            val matches = withContext(Dispatchers.IO) {
                ContactResolver.findMatches(this@VoiceAssistantActivity, query)
            }

            if (matches.isEmpty()) {
                speakAndShow("I could not find $query in your contacts.")
                return@launch
            }

            val first = matches.first()
            val second = matches.getOrNull(1)
            if (first.score >= 0.90 || second == null || first.score - second.score >= 0.10) {
                action(first)
                return@launch
            }

            AlertDialog.Builder(this@VoiceAssistantActivity)
                .setTitle("Which contact?")
                .setItems(matches.map { it.displayName }.toTypedArray()) { _, index ->
                    action(matches[index])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun readLatestMessage(contactQuery: String?) {
        showStatus("Checking recovered messages…")
        lifecycleScope.launch {
            val sender = resolveDatabaseSender(contactQuery)
            val message = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(applicationContext)
                    .messageDao()
                    .getLatestMessageForAssistant(sender)
            }

            if (message == null) {
                speakAndShow("No recovered message was found.")
                return@launch
            }

            val spoken = if (message.messageType.equals("VOICE", true)) {
                "${message.senderName} sent a voice message. Say play latest voice message to hear it."
            } else {
                "${message.senderName} said: ${message.messageText}"
            }
            speakAndShow(spoken)
        }
    }

    private fun playLatestVoice(contactQuery: String?) {
        showStatus("Looking for the latest recovered voice message…")
        lifecycleScope.launch {
            val sender = resolveDatabaseSender(contactQuery)
            val message = withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(applicationContext)
                    .messageDao()
                    .getLatestVoiceMessageForAssistant(sender)
            }

            val path = message?.mediaFilePath
            if (message == null || path.isNullOrBlank() || !File(path).exists()) {
                speakAndShow("I found no playable recovered voice message.")
                return@launch
            }

            try {
                player?.release()
                player = ExoPlayer.Builder(this@VoiceAssistantActivity).build().apply {
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
                    prepare()
                    playWhenReady = true
                }
                showStatus("Playing the latest voice message from ${message.senderName}.")
            } catch (_: Exception) {
                speakAndShow("The recovered voice file could not be played.")
            }
        }
    }

    private suspend fun resolveDatabaseSender(contactQuery: String?): String? {
        if (contactQuery.isNullOrBlank()) return null
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return contactQuery
        }
        return withContext(Dispatchers.IO) {
            ContactResolver.findMatches(this@VoiceAssistantActivity, contactQuery, 1)
                .firstOrNull()
                ?.displayName
                ?: contactQuery
        }
    }

    private fun speakAndShow(text: String) {
        showStatus(text)
        AssistantSpeaker.speak(this, text)
    }

    private fun showStatus(text: String) {
        tvAssistantStatus.text = text
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ).orEmpty()
        return enabled.contains(packageName, ignoreCase = true)
    }
}

private class SimpleItemSelectedListener(
    private val onSelected: (Int) -> Unit
) : android.widget.AdapterView.OnItemSelectedListener {
    override fun onItemSelected(
        parent: android.widget.AdapterView<*>?,
        view: View?,
        position: Int,
        id: Long
    ) {
        onSelected(position)
    }

    override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
}
