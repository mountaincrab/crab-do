package com.mountaincrab.crabdo.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.mountaincrab.crabdo.util.currentTimeMillis
import com.mountaincrab.crabdo.util.randomUUID

@Entity(tableName = "voice_threads")
data class VoiceThread(
    @PrimaryKey val userId: String,
    val generation: Long = 0,
    val lastSeq: Long = 0,
    val summary: String = "",
    val summarizedThroughSeq: Long = 0,
    val updatedAt: Long = currentTimeMillis()
)

@Entity(tableName = "voice_messages", indices = [Index("userId", "seq")])
data class VoiceMessage(
    @PrimaryKey val messageId: String = randomUUID(),
    val userId: String,
    val generation: Long,
    val turnId: String,
    val role: String,
    val text: String,
    val createdAt: Long = currentTimeMillis(),
    // Zero means locally committed, waiting for Firestore to assign a sequence.
    val seq: Long = 0
)

@Entity(tableName = "voice_calls", indices = [Index("userId")])
data class ToolCall(
    @PrimaryKey val operationId: String,
    val userId: String,
    val messageId: String,
    val callId: String,
    val name: String,
    val argsJson: String,
    val status: String,
    val resultJson: String,
    val entityId: String? = null,
    val beforeJson: String? = null,
    val writtenVersion: String? = null
)
