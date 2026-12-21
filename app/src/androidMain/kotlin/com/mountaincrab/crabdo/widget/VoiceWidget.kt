package com.mountaincrab.crabdo.widget

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.*
import androidx.glance.action.clickable
import androidx.glance.appwidget.*
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.layout.*
import androidx.glance.text.*
import androidx.glance.unit.ColorProvider
import com.mountaincrab.crabdo.MainActivity
import java.util.UUID

private const val ACTION = "com.mountaincrab.crabdo.VOICE"

// The exported launcher activity also receives arbitrary external intents.
// Only a shortcut/widget created here should automatically turn on the mic.
private fun token(context: Context): String {
    val prefs = context.getSharedPreferences("voice_launcher", Context.MODE_PRIVATE)
    return prefs.getString("token", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("token", it).apply()
    }
}

private fun voiceIntent(context: Context) = Intent(context, MainActivity::class.java)
    .setAction(ACTION).putExtra("launch_token", token(context))
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)

fun Intent.isVoiceLaunch(context: Context) = action == ACTION && getStringExtra("launch_token") == token(context)

fun pinVoice(context: Context): Boolean {
    val manager = context.getSystemService(ShortcutManager::class.java) ?: return false
    if (!manager.isRequestPinShortcutSupported) return false
    val shortcut = ShortcutInfo.Builder(context, "crabban-voice")
        .setShortLabel("Ask Crabban")
        .setIcon(Icon.createWithResource(context, context.applicationInfo.icon))
        .setIntent(voiceIntent(context)).build()
    return manager.requestPinShortcut(shortcut, null)
}

class VoiceWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget = VoiceWidget()
}

class VoiceWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val intent = voiceIntent(context)
        provideContent {
            Box(
                modifier = GlanceModifier.fillMaxSize().background(Color(0xFF234DC5)).cornerRadius(20.dp)
                    .clickable(actionStartActivity(intent)),
                contentAlignment = Alignment.Center
            ) {
                Text("Ask Crabban", style = TextStyle(color = ColorProvider(Color.White),
                    fontSize = 15.sp, fontWeight = FontWeight.Bold))
            }
        }
    }
}
