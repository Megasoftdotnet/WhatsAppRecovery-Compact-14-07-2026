package com.example.whatsapprecovery

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest
import java.util.Locale

object ChatAvatarStore {

    private const val PREFS_NAME =
        "chat_avatar_prefs"

    fun saveAvatar(
        context: Context,
        chatName: String,
        imageUri: Uri
    ): File? {
        val chatKey =
            getChatKey(chatName)

        val avatarsDir =
            File(context.filesDir, "chat_avatars")

        if (!avatarsDir.exists()) {
            avatarsDir.mkdirs()
        }

        val avatarFile =
            File(
                avatarsDir,
                getFileNameForKey(chatKey)
            )

        context.contentResolver
            .openInputStream(imageUri)
            ?.use { inputStream ->
                avatarFile.outputStream().use { outputStream ->
                    inputStream.copyTo(outputStream)
                }
            }
            ?: return null

        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(chatKey, avatarFile.absolutePath)
            .apply()

        return avatarFile
    }

    fun getAvatarFile(
        context: Context,
        chatName: String
    ): File? {
        val chatKey =
            getChatKey(chatName)

        val path =
            context
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(chatKey, null)
                ?: return null

        val file =
            File(path)

        return if (
            file.exists() &&
            file.length() > 0
        ) {
            file
        } else {
            null
        }
    }

    fun removeAvatar(
        context: Context,
        chatName: String
    ) {
        val chatKey =
            getChatKey(chatName)

        getAvatarFile(context, chatName)?.delete()

        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(chatKey)
            .apply()
    }

    private fun getChatKey(
        chatName: String
    ): String {
        return WhatsAppChatNormalizer
            .normalize(chatName)
            .trim()
            .lowercase(Locale.ROOT)
    }

    private fun getFileNameForKey(
        key: String
    ): String {
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(key.toByteArray())

        val hash =
            digest.joinToString("") { byte ->
                "%02x".format(byte.toInt() and 0xff)
            }

        return "$hash.avatar"
    }
}