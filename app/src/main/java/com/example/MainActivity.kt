package com.example.whatsapprecovery

import android.app.AlertDialog
import androidx.activity.result.ActivityResultLauncher
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import android.os.Environment
import androidx.core.content.FileProvider
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File


class MainActivity : AppCompatActivity() {
    fun checkAndRequestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // فحص ما إذا كان التطبيق يمتلك الصلاحية بالفعل
            if (!Environment.isExternalStorageManager()) {
                // إذا لم يمتلكها، نفتح شاشة الإعدادات الخاصة بـ "All files access"
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                val uri = Uri.fromParts("package", packageName, null)
                intent.data = uri
                startActivity(intent)
            }
        } else {
            // للأجهزة القديمة (أندرويد 10 وما دون)، استخدم طريقة طلب الصلاحيات العادية
            // ActivityCompat.requestPermissions(...)
        }
    }
    private lateinit var senderAdapter: SenderAdapter
    private lateinit var recyclerView: RecyclerView
    private lateinit var cbShowUnDeleted: CheckBox
    private lateinit var tvServiceStatus: TextView
    private lateinit var btnOpenMediaFolder: Button
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var spinnerSyncFrequency: Spinner
    private lateinit var etCustomSyncInterval: android.widget.EditText

    // 🔍 Added for Feature 1 (Search Bar integration)
    private lateinit var searchView: androidx.appcompat.widget.SearchView

    private var observationJob: Job? = null

    private lateinit var pickAvatarLauncher: ActivityResultLauncher<String>

    private var pendingAvatarChatName: String? = null

    private val mediaPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { results ->

            results.forEach { (permission, granted) ->
                Log.d(
                    "PermissionCheck",
                    "$permission granted=$granted"
                )
            }
        }

    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var btnFixAccessibility: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        requestMediaPermissionsIfNeeded()

        drawerLayout = findViewById(R.id.drawerLayout)
        val btnOpenDrawer = findViewById<ImageButton>(R.id.btnOpenDrawer)

        tvServiceStatus = findViewById(R.id.tvServiceStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus) // New status line
        btnFixAccessibility = findViewById(R.id.btnFixAccessibility) // New button in UI
        val btnEnableNotification = findViewById<Button>(R.id.btnEnableNotificationAccess)
        val btnEnableFileAccess = findViewById<Button>(R.id.btnEnableFileAccess)
        btnOpenMediaFolder = findViewById(R.id.btnOpenMediaFolder)
        val btnSyncMedia = findViewById<Button>(R.id.btnSyncMedia)
        val btnVoiceAssistant = findViewById<Button>(R.id.btnVoiceAssistant)
        val btnClearAllData = findViewById<Button>(R.id.btnClearAllData)

        spinnerSyncFrequency = findViewById(R.id.spinnerSyncFrequency)
        etCustomSyncInterval = findViewById(R.id.etCustomSyncInterval)
        setupSyncSpinner()

        pickAvatarLauncher =
            registerForActivityResult(
                ActivityResultContracts.GetContent()
            ) { uri: Uri? ->

                val chatName =
                    pendingAvatarChatName

                if (
                    uri != null &&
                    chatName != null
                ) {
                    ChatAvatarStore.saveAvatar(
                        context = this,
                        chatName = chatName,
                        imageUri = uri
                    )

                    senderAdapter.notifyDataSetChanged()
                }

                pendingAvatarChatName = null
            }

        //For import profile from contact
        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_CONTACTS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_CONTACTS),
                1001
            )
        }

        // 1. ربط الأزرار من الـ XML
        val btnOpenAppNotifications = findViewById<Button>(R.id.btnOpenAppNotifications)
        val btnOpenAccessibility = findViewById<Button>(R.id.btnOpenAccessibility)

        // 2. أمر فتح إعدادات إشعارات التطبيق
        btnOpenAppNotifications.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK // 🌟 تأكيد فتح نافذة جديدة
                }
                startActivity(intent)
                drawerLayout.closeDrawer(GravityCompat.START) // 🌟 إغلاق القائمة الجانبية
            } catch (e: Exception) {
                Toast.makeText(this, "Failed to open settings", Toast.LENGTH_SHORT).show()

            }
        }

        // 3. أمر فتح إعدادات إمكانية الوصول (Accessibility)
        btnOpenAccessibility.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(intent)
                drawerLayout.closeDrawer(GravityCompat.START)
            } catch (e: Exception) {
                Toast.makeText(this, "Failed to open accessibility", Toast.LENGTH_SHORT).show()

            }
        }

        btnVoiceAssistant.setOnClickListener {
            startActivity(Intent(this, VoiceAssistantActivity::class.java))
            drawerLayout.closeDrawer(GravityCompat.START)
        }

        btnSyncMedia.setOnClickListener {
            val intent = Intent(this, NotificationService::class.java)
            intent.action = "ACTION_SYNC_MEDIA"
            startService(intent)
            Toast.makeText(this, "Manual Sync Started...", Toast.LENGTH_SHORT).show()
        }

        cbShowUnDeleted = findViewById(R.id.cbShowUnDeleted)
        cbShowUnDeleted.isChecked = true // 🌟 Default to showing all messages
        recyclerView = findViewById(R.id.rvDeletedMessages)

        recyclerView.layoutManager = LinearLayoutManager(this)

        // 🌟 FEATURE 1 & 5 INTEGRATION: Adapter initialization with dual-action tracking callbacks

        senderAdapter = SenderAdapter(
            allChats = emptyList(),
            onItemClick = { deletedMessage ->
                val intent = Intent(this, ChatDetailActivity::class.java).apply {
                    putExtra("SENDER_NAME", deletedMessage.senderName)
                    putExtra("SHOW_ALL", cbShowUnDeleted.isChecked)
                }
                startActivity(intent)
            },

            onItemLongClick = { targetChat ->
                showDeleteChatDialog(targetChat)
            }
        )
        senderAdapter.onAvatarClick = { chatName ->
            showAvatarOptions(chatName)
        }
        recyclerView.adapter = senderAdapter

        // Initialize real-time search filtering engine
        setupSearchBar()

        btnOpenDrawer.setOnClickListener {
            drawerLayout.openDrawer(GravityCompat.START)
        }

        cbShowUnDeleted.setOnCheckedChangeListener { _, _ ->
            startObservingSenders()
        }

        btnEnableNotification.setOnClickListener {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            startActivity(intent)
        }

        btnEnableFileAccess.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                startActivity(intent)
            } else {
                Toast.makeText(this, "Media backup access is automatic on this version.", Toast.LENGTH_SHORT).show()
            }
        }

        btnOpenMediaFolder.setOnClickListener {
            val backupDir = File(getExternalFilesDir(null), "RecoveredMedia")
            if (!backupDir.exists()) backupDir.mkdirs()

            try {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", backupDir)
                intent.putExtra("android.provider.extra.INITIAL_URI", uri)
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

                startActivity(intent)
            } catch (e: Exception) {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                startActivity(Intent.createChooser(intent, "Select: Android > data > $packageName > files > RecoveredMedia"))
            }
        }

        btnClearAllData.setOnClickListener {

            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Start From Zero?")
                .setMessage("This will delete all recovered chats and files.")
                .setPositiveButton("Clear All") { _, _ ->
                    clearAllData()
                    drawerLayout.closeDrawer(GravityCompat.START)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        updateStatusIndicator()
        startObservingSenders()
        updateMediaCount()
    }

    private fun showAvatarOptions(
        chatName: String
    ) {
        val options =
            arrayOf(
                "Choose photo",
                "Remove custom photo"
            )

        AlertDialog.Builder(this)
            .setTitle(chatName)
            .setItems(options) { _, which ->

                when (which) {
                    0 -> {
                        pendingAvatarChatName = chatName
                        pickAvatarLauncher.launch("image/*")
                    }

                    1 -> {
                        ChatAvatarStore.removeAvatar(
                            context = this,
                            chatName = chatName
                        )

                        senderAdapter.notifyDataSetChanged()
                    }
                }
            }
            .show()
    }

    private val audioPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->

            Log.d(
                "PermissionCheck",
                "READ_MEDIA_AUDIO granted=$granted"
            )

            // After the audio decision, check photos and videos.
            requestVisualMediaPermissionIfNeeded()
        }

    private val visualPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { results ->

            results.forEach { (permission, granted) ->
                Log.d(
                    "PermissionCheck",
                    "$permission granted=$granted"
                )
            }
        }

    private val legacyStoragePermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->

            Log.d(
                "PermissionCheck",
                "READ_EXTERNAL_STORAGE granted=$granted"
            )
        }

    private fun openNotificationAccessSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            )
        } catch (exception: Exception) {
            Log.e(
                "NotificationAccess",
                "Could not open notification settings",
                exception
            )
        }
    }

    private fun requestMediaPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {

            val audioGranted =
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.READ_MEDIA_AUDIO
                ) == PackageManager.PERMISSION_GRANTED

            if (!audioGranted) {
                audioPermissionLauncher.launch(
                    Manifest.permission.READ_MEDIA_AUDIO
                )
            } else {
                requestVisualMediaPermissionIfNeeded()
            }

        } else {
            val storageGranted =
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.READ_EXTERNAL_STORAGE
                ) == PackageManager.PERMISSION_GRANTED

            if (!storageGranted) {
                legacyStoragePermissionLauncher.launch(
                    Manifest.permission.READ_EXTERNAL_STORAGE
                )
            }
        }
    }

    private fun requestVisualMediaPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return
        }

        val imagesGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED

        val videosGranted =
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_VIDEO
            ) == PackageManager.PERMISSION_GRANTED

        val limitedAccessGranted =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                false
            }

        /*
         * Do not show the dialog again when the user already chose:
         * - Allow all, or
         * - Allow limited access
         */
        if (
            (imagesGranted && videosGranted) ||
            limitedAccessGranted
        ) {
            Log.d(
                "PermissionCheck",
                "Visual permission already available. " +
                        "full=${imagesGranted && videosGranted}, " +
                        "limited=$limitedAccessGranted"
            )
            return
        }

        val permissions =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                )
            } else {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO
                )
            }

        visualPermissionLauncher.launch(permissions)
    }

    override fun onResume() {
        super.onResume()
        updateStatusIndicator()
        updateMediaCount()
    }

    // 🔍 FEATURE 1: Binds the text listener of the SearchView widget to filter adapter rows
    private fun setupSearchBar() {
        searchView = findViewById(R.id.searchView)
        searchView.setOnQueryTextListener(object : androidx.appcompat.widget.SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean {
                return false
            }

            override fun onQueryTextChange(newText: String?): Boolean {
                senderAdapter.filter(newText.orEmpty())
                return true
            }
        })
// 🌟 السطر الأهم: إزالة التركيز التلقائي لمنع الكيبورد من الظهور عند فتح التطبيق
        searchView.clearFocus()
    }

    // 🌟 FEATURE 5: Authentic confirmation dialog box before removing active items from SQLite
// 🌟 Updated to use senderName as the key for deletion lookup
    private fun showDeleteChatDialog(chat: DeletedMessage) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Delete Chat")
            .setMessage("Are you sure you want to remove all logs and history for ${chat.senderName}?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val database = AppDatabase.getDatabase(applicationContext)

                    // ✅ Fixed: Using chat.senderName instead of chatOwnerJid
                    database.messageDao().deleteMessagesBySender(chat.senderName)

                    launch(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Conversation Removed", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestMediaPermissions() {
        val permissions = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                )
            }

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO
                )
            }

            else -> {
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE
                )
            }
        }

        mediaPermissionLauncher.launch(permissions)
    }

    private fun setupSyncSpinner() {
        val options = listOf("Fast (30s)", "Balanced (15m)", "Slow (1h)", "Custom (sec)", "Manual Only")
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, options)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spinnerSyncFrequency.adapter = adapter

        val prefs = getSharedPreferences("SyncSettings", MODE_PRIVATE)
        val savedInterval = prefs.getLong("sync_interval_ms", 900000L)
        val isCustom = prefs.getBoolean("is_custom_interval", false)

        if (isCustom) {
            spinnerSyncFrequency.setSelection(3)
            etCustomSyncInterval.visibility = android.view.View.VISIBLE
            etCustomSyncInterval.setText((savedInterval / 1000).toString())
        } else {
            val selection = when (savedInterval) {
                30000L -> 0
                900000L -> 1
                3600000L -> 2
                0L -> 4
                else -> 1
            }
            spinnerSyncFrequency.setSelection(selection)
        }

        spinnerSyncFrequency.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                if (position == 3) { // Custom
                    etCustomSyncInterval.visibility = android.view.View.VISIBLE
                    prefs.edit().putBoolean("is_custom_interval", true).apply()
                } else {
                    etCustomSyncInterval.visibility = android.view.View.GONE
                    val newInterval = when (position) {
                        0 -> 30000L
                        1 -> 900000L
                        2 -> 3600000L
                        4 -> 0L
                        else -> 900000L
                    }
                    prefs.edit().putLong("sync_interval_ms", newInterval).putBoolean("is_custom_interval", false).apply()
                    notifyServiceOfSyncUpdate()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        etCustomSyncInterval.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (spinnerSyncFrequency.selectedItemPosition == 3) {
                    val seconds = s.toString().toLongOrNull() ?: 0L
                    prefs.edit().putLong("sync_interval_ms", seconds * 1000).apply()
                    notifyServiceOfSyncUpdate()
                }
            }
        })
    }

    private fun notifyServiceOfSyncUpdate() {
        val intent = Intent(this, NotificationService::class.java)
        intent.action = "ACTION_UPDATE_SYNC_DELAY"
        startService(intent)
    }

    private fun updateMediaCount() {
        val backupDir = File(getExternalFilesDir(null), "RecoveredMedia")
        var totalFiles = 0
        if (backupDir.exists()) {
            backupDir.walkTopDown().forEach { if (it.isFile) totalFiles++ }
        }
        btnOpenMediaFolder.text = "Open Backup Folder ($totalFiles files caught)"
    }

    private fun updateStatusIndicator() {
        val hasNotification = isNotificationServiceEnabled()
        val hasFileAccess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.os.Environment.isExternalStorageManager()
        } else {
            true
        }
        val isAccessibilityActive = isAccessibilityServiceRunning()

        // 🟢 Notification & File Status
        if (hasNotification && hasFileAccess) {
            tvServiceStatus.text = "✅ SERVICE ACTIVE"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
        } else if (!hasNotification) {
            tvServiceStatus.text = "❌ ENABLE NOTIFICATION ACCESS"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
        } else {
            tvServiceStatus.text = "⚠️ ENABLE FILE ACCESS"
            tvServiceStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_orange_dark))
        }

        // 🔵 Accessibility Status
        if (isAccessibilityActive) {
            tvAccessibilityStatus.text = "✅ Accessibility: Working"
            tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_dark))
            btnFixAccessibility.visibility = android.view.View.VISIBLE
            btnFixAccessibility.text = "Battery Settings"
            btnFixAccessibility.setOnClickListener {
                openBatteryOptimizationSettings()
            }
        } else {
            tvAccessibilityStatus.text = "⚠️ Accessibility: Not Working"
            tvAccessibilityStatus.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_dark))
            btnFixAccessibility.visibility = android.view.View.VISIBLE
            btnFixAccessibility.text = "Fix Now"
            btnFixAccessibility.setOnClickListener {
                openAccessibilitySettings()
            }
        }
    }

    private fun openBatteryOptimizationSettings() {
        try {
            val intent = android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            startActivity(intent)
        } catch (e: Exception) {
            val intent = android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
            startActivity(intent)
        }
    }

    private fun isAccessibilityServiceRunning(): Boolean {
        // Check 1: Is it enabled in settings?
        val flat = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        val isEnabled = flat?.contains(packageName) == true || flat?.contains("WhatsAppAccessibilityService") == true

        if (!isEnabled) return false

        // Check 2: Real Heartbeat (Is the process actually alive?)
        val prefs = getSharedPreferences("ServiceHealth", android.content.Context.MODE_PRIVATE)
        val lastHeartbeat = prefs.getLong("last_accessibility_heartbeat", 0L)
        val now = System.currentTimeMillis()

        // If the service hasn't checked in for 10 minutes, consider it "Frozen"
        // (increased from 2 minutes to be more lenient)
        return (now - lastHeartbeat) < 600_000
    }

    private fun isNotificationServiceEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        return flat != null && (flat.contains(packageName) || flat.contains("$packageName/com.example.whatsapprecovery.NotificationService"))
    }

    private fun clearAllData() {
        lifecycleScope.launch(Dispatchers.IO) {
            val database = AppDatabase.getDatabase(applicationContext)

            // 1. مسح الرسائل والصور
            database.messageDao().deleteAllMessages()

            // 🌟 2. التعديل الجديد: مسح جدول الإشعارات العالقة
            database.messageDao().clearAllPendingNotifications()

            // 3. مسح الملفات من الذاكرة
            val backupDir = File(getExternalFilesDir(null), "RecoveredMedia")
            if (backupDir.exists()) {
                backupDir.listFiles()?.forEach { it.deleteRecursively() }
            }

            // 4. تحديث الشاشة
            launch(Dispatchers.Main) {
                Toast.makeText(this@MainActivity, "Data & Pending Notifications Cleared", Toast.LENGTH_SHORT).show()
                updateMediaCount()
            }
        }
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == R.id.action_voice_assistant) {
            startActivity(Intent(this, VoiceAssistantActivity::class.java))
            return true
        }
        if (item.itemId == R.id.action_sync_settings) {
            showSyncDialog()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    // دالة لفتح صفحة إشعارات التطبيق
    private fun openAppNotificationSettings() {
        val intent = android.content.Intent().apply {
            action = android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
            putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
        }
        startActivity(intent)
    }

    // دالة لفتح صفحة إمكانية الوصول
    private fun openAccessibilitySettings() {
        val intent = android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
        startActivity(intent)
    }

    private fun showSyncDialog() {
        val options = arrayOf("Fast (30s)", "Balanced (15m)", "Slow (1h)", "Custom (sec)", "Manual Only")
        val prefs = getSharedPreferences("SyncSettings", MODE_PRIVATE)
        val savedInterval = prefs.getLong("sync_interval_ms", 900000L)
        val isCustom = prefs.getBoolean("is_custom_interval", false)

        var selectedIndex = if (isCustom) 3 else when (savedInterval) {
            30000L -> 0
            900000L -> 1
            3600000L -> 2
            0L -> 4
            else -> 1
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Select Sync Frequency")
            .setSingleChoiceItems(options, selectedIndex) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton("Save") { _, _ ->
                if (selectedIndex == 3) { // Custom
                    showCustomIntervalDialog()
                } else {
                    val finalInterval = when (selectedIndex) {
                        0 -> 30000L
                        1 -> 900000L
                        2 -> 3600000L
                        4 -> 0L
                        else -> 900000L
                    }
                    prefs.edit()
                        .putLong("sync_interval_ms", finalInterval)
                        .putBoolean("is_custom_interval", false)
                        .apply()

                    spinnerSyncFrequency.setSelection(selectedIndex)
                    notifyServiceOfSyncUpdate()
                    Toast.makeText(this, "Sync preference updated", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showCustomIntervalDialog() {
        val prefs = getSharedPreferences("SyncSettings", MODE_PRIVATE)
        val current = prefs.getLong("sync_interval_ms", 900000L) / 1000
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(current.toString())
            setSelection(text.length)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Custom Interval (Seconds)")
            .setMessage("Enter minimum seconds (0 = manual only):")
            .setView(input)
            .setPositiveButton("Set") { _, _ ->
                val seconds = input.text.toString().toLongOrNull() ?: 0L
                prefs.edit()
                    .putLong("sync_interval_ms", seconds * 1000)
                    .putBoolean("is_custom_interval", true)
                    .apply()

                spinnerSyncFrequency.setSelection(3)
                etCustomSyncInterval.setText(seconds.toString())
                etCustomSyncInterval.visibility = android.view.View.VISIBLE
                notifyServiceOfSyncUpdate()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startObservingSenders() {
        observationJob?.cancel()
        observationJob = lifecycleScope.launch {
            val database = AppDatabase.getDatabase(applicationContext)
            val showAll = if (cbShowUnDeleted.isChecked) 1 else 0

            database.messageDao().getFilteredSendersFlow(showAll).collectLatest { rawMessages ->
                val processedSenders = rawMessages
                    .map { message ->
                        val normalizedName = WhatsAppChatNormalizer.normalize(message.senderName)
                        message.copy(senderName = normalizedName)
                    }
                    .groupBy { it.senderName }
                    .mapValues { (_, groupList) ->
                        groupList.maxByOrNull { it.timestamp }
                    }
                    .values
                    .filterNotNull()
                    .sortedWith(
                        compareByDescending<DeletedMessage> {
                            it.timestamp
                        }.thenByDescending {
                            it.id
                        }
                    )

                senderAdapter.updateData(processedSenders)
            }
        }
    }
}