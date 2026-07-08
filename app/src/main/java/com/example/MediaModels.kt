package com.example.whatsapprecovery

enum class MediaKind {
    IMAGE,
    VIDEO,
    VOICE,
    GIF
}

data class BackedUpMedia(
    val key: String,
    val kind: MediaKind,
    val localPath: String,
    val originalUri: String,
    val displayName: String,
    val relativePath: String?,
    val detectedAt: Long,
    val isOutgoing: Boolean = false
)