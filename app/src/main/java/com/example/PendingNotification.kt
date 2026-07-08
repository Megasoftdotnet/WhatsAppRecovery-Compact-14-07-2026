package com.example.whatsapprecovery

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "pending_notifications")
data class PendingNotification(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val senderName: String,
    val textContent: String,
    val timestamp: Long,
    val packageName: String,
    val isViewOnce: Boolean = false
)