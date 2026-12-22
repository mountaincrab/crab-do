package com.mountaincrab.crabdo.agent

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.mountaincrab.crabdo.data.local.entity.OneOffReminderEntity
import com.mountaincrab.crabdo.data.local.entity.ToolCall
import com.mountaincrab.crabdo.data.local.entity.VoiceMessage
import com.mountaincrab.crabdo.data.model.SyncStatus

// Only the presentation is grouped. Each call retains its own receipt and position in model history.
internal fun chatRows(messages: List<VoiceMessage>): List<List<VoiceMessage>> {
    val tools = messages.filter { it.role == "tool" }.groupBy { it.turnId }
    return messages.mapNotNull { message ->
        if (message.role != "tool") listOf(message)
        else tools.getValue(message.turnId).takeIf { it.first().messageId == message.messageId }
    }
}

@Composable
internal fun ChatBubble(text: String, role: String, details: String = "") {
    val mine = role == "user"
    val error = role == "error"
    val colors = MaterialTheme.colorScheme
    var expanded by rememberSaveable(text, details) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = when {
                mine -> colors.primary
                error -> colors.errorContainer
                else -> colors.surfaceVariant
            },
            contentColor = when {
                mine -> colors.onPrimary
                error -> colors.onErrorContainer
                else -> Color.White
            },
            modifier = Modifier.padding(start = if (mine) 38.dp else 0.dp, end = if (mine) 0.dp else 24.dp)
                .then(if (details.isEmpty()) Modifier else Modifier.clickable { expanded = !expanded })
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                if (details.isEmpty()) {
                    Text(text, style = MaterialTheme.typography.bodyLarge)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        ExpandIcon(expanded, "error details")
                    }
                    if (expanded) {
                        Spacer(Modifier.height(8.dp))
                        Text(details, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ToolBubble(
    messages: List<VoiceMessage>, tools: Map<String, ToolCall>, active: List<OneOffReminderEntity>,
    busy: Boolean, undo: (ToolCall) -> Unit
) {
    val grouped = messages.size > 1
    var open by rememberSaveable { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth().padding(end = 24.dp), shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
        Column {
            if (grouped) {
                ToolHeader("${messages.size} tools used", open) { open = !open }
            }
            for (message in messages) key(message.messageId) {
                val tool = tools[message.messageId]
                if (!grouped || open) {
                    var expanded by rememberSaveable { mutableStateOf(false) }
                    Column(Modifier.padding(start = if (grouped) 14.dp else 0.dp)) {
                        val name = tool?.name ?: "tool"
                        ToolHeader(if (grouped) name else "Used $name", expanded) { expanded = !expanded }
                        if (expanded) {
                            Column(Modifier.padding(horizontal = 14.dp).padding(bottom = 12.dp)) {
                                if (tool != null && tool.argsJson.isNotBlank()) {
                                    ToolData("Arguments", tool.argsJson)
                                    Spacer(Modifier.height(8.dp))
                                }
                                ToolData("Result", tool?.resultJson ?: message.text)
                            }
                        }
                    }
                }
                if (tool?.writtenVersion != null) {
                    val reminder = active.find { it.id == tool.entityId }
                    if (reminder != null && reminder.agentOperationId == tool.writtenVersion) {
                        if (reminder.syncStatus == SyncStatus.PENDING) {
                            Text("Saved on device · waiting to sync", Modifier.padding(horizontal = 14.dp),
                                style = MaterialTheme.typography.labelSmall)
                        }
                        if (tool.name == "updateReminder") {
                            TextButton(onClick = { undo(tool) }, enabled = !busy) { Text("Undo") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolHeader(label: String, expanded: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 48.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        ExpandIcon(expanded, "tool details")
    }
}

@Composable
private fun ExpandIcon(expanded: Boolean, label: String) {
    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
        if (expanded) "Hide $label" else "Show $label")
}

@Composable
private fun ToolData(label: String, json: String) {
    Text(label, style = MaterialTheme.typography.labelMedium)
    Text(remember(json) { json.prettyJson() }, style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface)
}

private fun String.prettyJson(): String = runCatching {
    when (trim().firstOrNull()) {
        '{' -> org.json.JSONObject(this).toString(2)
        '[' -> org.json.JSONArray(this).toString(2)
        else -> this
    }
}.getOrDefault(this)
