package com.example.whatsapprecovery

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.time.delay
import kotlinx.coroutines.withContext

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.time.toDuration

class CorrelationEngine(private val context: Context) {

    private val TAG = "CorrelationEngine"
    private val db = AppDatabase.getDatabase(context)
    private val dao = db.messageDao() // استخدام الـ DAO الخاص بك

    suspend fun onFileDropped(fileFullPath: String, folderName: String) {

        Log.d("BugTracker", "3. Engine received file: $fileFullPath. Waiting 1.5 seconds...")

        kotlinx.coroutines.delay(1500.toDuration(kotlin.time.DurationUnit.MILLISECONDS))
        val currentTime = System.currentTimeMillis()

        // 1️⃣ Copy file to internal storage immediately to prevent deletion
        val savedPath = copyFileToInternalStorage(fileFullPath, folderName) ?: fileFullPath

        // 2️⃣ Search for a matching notification within the last 15 seconds
        val startTime = currentTime - 15000
        val pendingNotification = dao.findMatchingNotification(startTime, currentTime + 5000)

        if (pendingNotification != null) {
            Log.d("BugTracker", "3. Engine received file: $fileFullPath. Starting investigation...")

            val newMessage = DeletedMessage(
                id = 0,
                senderName = pendingNotification.senderName,
                messageText = pendingNotification.textContent,
                timestamp = currentTime,
                messageType = "media",
                mediaFilePath = savedPath,
                isDeleted = false,
                isViewOnce = pendingNotification.isViewOnce
            )
            dao.insertMessage(newMessage)
            dao.deletePending(pendingNotification)
        } else {


            val activeChat = ActiveChatTracker.currentChatName
            Log.d("BugTracker", "3(B). No Notification found! Asking Screen Reader... Answer is: $activeChat")
            val finalSenderName = when {
                activeChat != null -> {
                    Log.d(TAG, "🎯 Matched with Active Chat: $activeChat")
                    activeChat
                }
                else -> {
                    // 🚀 NEW FALLBACK: Look for any recent text message activity
                    val recentMessage = dao.getMostRecentMessage(currentTime - 20000)
                    if (recentMessage != null) {
                        Log.d(TAG, "🎯 Matched with Recent Message from: ${recentMessage.senderName}")
                        recentMessage.senderName
                    } else {
                        Log.d(TAG, "⚠️ No matches found, assigning to Unassigned Media")
                        "Unassigned Media"
                    }
                }
            }

            val newMessage = DeletedMessage(
                id = 0,
                senderName = finalSenderName,
                messageText = "Captured: $folderName",
                timestamp = currentTime,
                messageType = "media",
                mediaFilePath = savedPath,
                isDeleted = false,
                isViewOnce = false
            )
            dao.insertMessage(newMessage)
        }
        
        // Clean up old pending entries
        dao.purgeExpiredPending(currentTime - 60000)
    }

    private fun determineMessageType(path: String): String {
        val lower = path.lowercase()
        return when {
            // 🌟 التعديل هنا: غيرنا الاسم لكي تلقطه الواجهة وتظهر زر الـ Play
            lower.endsWith(".opus") || lower.endsWith(".m4a") -> "Voice message"

            // يفضل تغيير هذه أيضاً لترتيب الواجهة لاحقاً
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") -> "Photo"
            lower.endsWith(".mp4") -> "Video"

            else -> "text"
        }
    }

    private fun copyFileToInternalStorage(sourcePath: String, folder: String): String? {
        return try {
            val srcFile = File(sourcePath)
            if (!srcFile.exists()) return null

            val targetDir = File(context.getExternalFilesDir(null), "RecoveredMedia/$folder")
            if (!targetDir.exists()) targetDir.mkdirs()

            val destFile = File(targetDir, srcFile.name)

            FileInputStream(srcFile).use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output)
                }
            }
            destFile.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to copy file: ${e.message}")
            null
        }
    }
}