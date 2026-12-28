package me.shadow.antimatter.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.shadow.antimatter.terminal.TerminalPanel
import me.shadow.antimatter.terminal.TerminalRepository
import me.shadow.antimatter.workspace.ProjectsPanel

private enum class WorkspaceMode { TERMINAL, PROJECTS }

private const val WORKSPACE_PREFS = "workspace_ui"
private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"

@Composable
fun WorkspaceScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    var mode by remember { mutableStateOf(WorkspaceMode.TERMINAL) }
    var terminalEnabled by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Whether granted or denied, terminal sessions are usable; a denied
        // notification permission only hides the ongoing service notification.
        terminalEnabled = true
    }

    LaunchedEffect(Unit) {
        if (shouldRequestNotificationPermission(appContext)) {
            val launched = runCatching {
                permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }.isSuccess
            if (launched) {
                workspacePrefs(appContext)
                    .edit()
                    .putBoolean(KEY_NOTIFICATION_ASKED, true)
                    .apply()
            } else {
                terminalEnabled = true
            }
        } else {
            terminalEnabled = true
        }
    }

    LaunchedEffect(terminalEnabled) {
        if (terminalEnabled) {
            withContext(Dispatchers.IO) {
                TerminalRepository.ensureStarted(appContext)
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row {
            ModeButton(
                label = "Terminal",
                selected = mode == WorkspaceMode.TERMINAL,
                onClick = { mode = WorkspaceMode.TERMINAL },
            )
            Spacer(modifier = Modifier.width(8.dp))
            ModeButton(
                label = "Projects",
                selected = mode == WorkspaceMode.PROJECTS,
                onClick = { mode = WorkspaceMode.PROJECTS },
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        when (mode) {
            WorkspaceMode.TERMINAL -> TerminalPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )

            WorkspaceMode.PROJECTS -> ProjectsPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                onTerminalOpened = { mode = WorkspaceMode.TERMINAL },
            )
        }
    }
}

private fun shouldRequestNotificationPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    if (granted) return false
    return !workspacePrefs(context).getBoolean(KEY_NOTIFICATION_ASKED, false)
}

private fun workspacePrefs(context: Context) =
    context.applicationContext.getSharedPreferences(WORKSPACE_PREFS, Context.MODE_PRIVATE)

@Composable
private fun ModeButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
            contentColor = if (selected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        ),
    ) {
        Text(label)
    }
}
