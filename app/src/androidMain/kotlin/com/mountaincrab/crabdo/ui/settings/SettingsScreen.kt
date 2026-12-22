package com.mountaincrab.crabdo.ui.settings

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.mountaincrab.crabdo.BuildConfig
import com.mountaincrab.crabdo.notification.AppPermissions
import com.mountaincrab.crabdo.preferences.UserPreferencesRepository
import com.mountaincrab.crabdo.ui.navigation.Screen
import com.mountaincrab.crabdo.ui.theme.AppTheme
import com.mountaincrab.crabdo.ui.theme.GradientIconBlock
import com.mountaincrab.crabdo.ui.theme.ThemeViewModel
import org.koin.compose.viewmodel.koinViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    navController: NavController,
    viewModel: SettingsViewModel = koinViewModel(),
    themeViewModel: ThemeViewModel = koinViewModel()
) {
    val boards by viewModel.boards.collectAsStateWithLifecycle()
    val pinnedBoardId by viewModel.pinnedBoardId.collectAsStateWithLifecycle()
    val autoDismissMinutes by viewModel.autoDismissMinutes.collectAsStateWithLifecycle()
    val voicePauseSeconds by viewModel.voicePauseSeconds.collectAsStateWithLifecycle(
        UserPreferencesRepository.DEFAULT_VOICE_PAUSE_SECONDS
    )
    val currentTheme by themeViewModel.appTheme.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Special permissions are granted in system settings, so re-check on return.
    var canScheduleExactAlarms by remember { mutableStateOf(viewModel.canScheduleExactAlarms) }
    var canUseFullScreenIntent by remember { mutableStateOf(AppPermissions.canUseFullScreenIntent(context)) }
    LifecycleResumeEffect(Unit) {
        canScheduleExactAlarms = viewModel.canScheduleExactAlarms
        canUseFullScreenIntent = AppPermissions.canUseFullScreenIntent(context)
        onPauseOrDispose { }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GradientIconBlock(icon = Icons.Default.Settings, size = 36)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            "Settings",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Account card
            SectionCard {
                ListItem(
                    headlineContent = {
                        Text(
                            viewModel.userDisplayName ?: viewModel.userEmail ?: "Signed in",
                            fontWeight = FontWeight.Bold
                        )
                    },
                    supportingContent = {
                        Text(viewModel.userEmail ?: "Signed in with Google")
                    },
                    trailingContent = {
                        TextButton(onClick = {
                            viewModel.signOut {
                                navController.navigate(Screen.Login.route) {
                                    popUpTo(navController.graph.startDestinationId) {
                                        inclusive = true
                                    }
                                    launchSingleTop = true
                                }
                            }
                        }) { Text("Sign out") }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }

            // Appearance
            SectionLabel("APPEARANCE")
            SectionCard {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        AppTheme.entries.forEach { theme ->
                            ThemeSwatch(
                                theme = theme,
                                selected = theme == currentTheme,
                                onClick = { themeViewModel.setTheme(theme) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }

            // Pinned board
            SectionLabel("PINNED BOARD")
            SectionCard {
                var expanded by remember { mutableStateOf(false) }
                val pinnedBoard = boards.find { it.id == pinnedBoardId }
                ListItem(
                    headlineContent = { Text("Pinned board", fontWeight = FontWeight.Bold) },
                    supportingContent = { Text(pinnedBoard?.title ?: "None") },
                    trailingContent = {
                        Box {
                            TextButton(onClick = { expanded = true }) { Text("Change") }
                            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                DropdownMenuItem(
                                    text = { Text("None") },
                                    onClick = { viewModel.setPinnedBoard(null); expanded = false }
                                )
                                boards.forEach { board ->
                                    DropdownMenuItem(
                                        text = { Text(board.title) },
                                        onClick = { viewModel.setPinnedBoard(board.id); expanded = false }
                                    )
                                }
                            }
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }

            SectionLabel("ASK CRABBAN")
            SectionCard {
                var expanded by remember { mutableStateOf(false) }
                ListItem(
                    headlineContent = { Text("Voice auto-send delay", fontWeight = FontWeight.Bold) },
                    supportingContent = { Text("After a pause of $voicePauseSeconds seconds") },
                    trailingContent = {
                        Box {
                            TextButton(onClick = { expanded = true }) { Text("Change") }
                            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                UserPreferencesRepository.VOICE_PAUSE_RANGE.forEach { seconds ->
                                    DropdownMenuItem(
                                        text = { Text("$seconds seconds") },
                                        trailingIcon = {
                                            if (seconds == voicePauseSeconds) Icon(Icons.Default.Check, "Selected")
                                        },
                                        onClick = {
                                            viewModel.setVoicePauseSeconds(seconds)
                                            expanded = false
                                        }
                                    )
                                }
                            }
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }

            // Alarms
            SectionLabel("ALARMS")
            SectionCard {
                var expanded by remember { mutableStateOf(false) }
                ListItem(
                    headlineContent = { Text("Auto-dismiss alarms", fontWeight = FontWeight.Bold) },
                    supportingContent = {
                        Text(
                            if (autoDismissMinutes <= 0) "Ring until dismissed"
                            else "After ${autoDismissMinutes} ${if (autoDismissMinutes == 1) "minute" else "minutes"}"
                        )
                    },
                    trailingContent = {
                        Box {
                            TextButton(onClick = { expanded = true }) { Text("Change") }
                            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                                listOf(0, 1, 2, 5, 10, 15, 30, 60).forEach { minutes ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (minutes <= 0) "Never"
                                                else "$minutes ${if (minutes == 1) "minute" else "minutes"}"
                                            )
                                        },
                                        onClick = {
                                            viewModel.setAutoDismissMinutes(minutes)
                                            expanded = false
                                        }
                                    )
                                }
                            }
                        }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }

            // Exact alarm permission
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !canScheduleExactAlarms) {
                PermissionWarningCard(
                    title = "Exact alarms not permitted",
                    message = "Tap to grant permission for precise reminder timing",
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM))
                        }
                    }
                )
            }

            // Full-screen notification permission (Android 14+)
            if (!canUseFullScreenIntent) {
                PermissionWarningCard(
                    title = "Full-screen alarms not permitted",
                    message = "Tap to allow alarms to show over the lock screen",
                    onClick = { AppPermissions.openFullScreenIntentSettings(context) }
                )
            }

            // System app settings
            SectionLabel("SYSTEM")
            SectionCard {
                ListItem(
                    modifier = Modifier.clickable { AppPermissions.openAppSettings(context) },
                    headlineContent = { Text("App settings", fontWeight = FontWeight.Bold) },
                    supportingContent = { Text("Notifications, permissions and battery in Android settings") },
                    trailingContent = {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null)
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }

            // About
            SectionLabel("ABOUT")
            SectionCard {
                ListItem(
                    leadingContent = {
                        androidx.compose.foundation.Image(
                            painter = androidx.compose.ui.res.painterResource(id = com.mountaincrab.crabdo.R.drawable.ic_crab_mark),
                            contentDescription = null,
                            modifier = Modifier.size(40.dp)
                        )
                    },
                    headlineContent = { Text("Crab Do", fontWeight = FontWeight.Bold) },
                    supportingContent = { Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})") },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent)
                )
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PermissionWarningCard(title: String, message: String, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        ),
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Warning, contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp)
    )
}

@Composable
private fun SectionCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        content()
    }
}

@Composable
private fun ThemeSwatch(
    theme: AppTheme,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Thumbnail surfaces — should mirror each theme's surface ladder.
    // Retro picks up the slightly lighter ladder from the updated design
    // system tokens so the swatch matches what the user actually sees.
    val bg = when (theme) {
        AppTheme.DEEP_NAVY -> Color(0xFF131A2E)
        AppTheme.CHARCOAL -> Color(0xFF141414)
        AppTheme.SLATE -> Color(0xFF20232E)
        AppTheme.RETRO -> Color(0xFF29153A)
    }
    val inner = when (theme) {
        AppTheme.DEEP_NAVY -> Color(0xFF1C2340)
        AppTheme.CHARCOAL -> Color(0xFF1E1E1E)
        AppTheme.SLATE -> Color(0xFF2A2E3C)
        AppTheme.RETRO -> Color(0xFF2E1438)
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(bg)
                .then(
                    if (selected)
                        Modifier.border(
                            2.dp,
                            MaterialTheme.colorScheme.primary,
                            RoundedCornerShape(12.dp)
                        )
                    else Modifier.border(
                        1.dp,
                        MaterialTheme.colorScheme.outline,
                        RoundedCornerShape(12.dp)
                    )
                )
                .clickable(onClick = onClick)
                .padding(10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.7f)
                        .height(8.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(inner)
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(inner)
                )
            }
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(20.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = "Selected",
                        tint = Color.White,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = theme.displayName,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
