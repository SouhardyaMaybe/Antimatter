package me.shadow.antimatter

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import me.shadow.antimatter.runtime.BootstrapInstallResult
import me.shadow.antimatter.runtime.BootstrapInstaller
import me.shadow.antimatter.runtime.Userland
import me.shadow.antimatter.terminal.TerminalScreen
import me.shadow.antimatter.ui.AppShell
import me.shadow.antimatter.ui.InstallState
import me.shadow.antimatter.ui.theme.AntimatterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            AntimatterTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AntimatterApp()
                }
            }
        }
    }
}

@Composable
private fun AntimatterApp() {
    val context = LocalContext.current
    val supported = remember { Userland.isSupportedAbi() }
    val unsupportedMessage = remember {
        "Bootstrap userland requires ${Userland.REQUIRED_ABI}. " +
            "This device reports: ${Userland.reportedAbis()}."
    }
    val stateFlow = remember {
        MutableStateFlow<InstallState>(
            if (supported) {
                InstallState.Preparing
            } else {
                InstallState.Unsupported(unsupportedMessage)
            },
        )
    }
    val installState by stateFlow.collectAsState()
    var attempt by remember { mutableStateOf(0) }
    var showTerminal by remember { mutableStateOf(false) }
    var shellGeneration by rememberSaveable { mutableStateOf(0) }
    val shellStateHolder = rememberSaveableStateHolder()
    var permissionAskedThisSession by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        // Whether granted or denied, terminal sessions still work; a denied
        // notification permission only hides the ongoing service notification.
    }

    LaunchedEffect(attempt, supported) {
        if (!supported) {
            stateFlow.value = InstallState.Unsupported(unsupportedMessage)
            return@LaunchedEffect
        }
        stateFlow.value = InstallState.Preparing
        val appContext = context.applicationContext
        val outcome = withContext(Dispatchers.IO) {
            val installer = BootstrapInstaller(appContext)
            val existing = installer.checkInstalled()
            if (existing != null) {
                existing
            } else {
                val upgrading = installer.hasExistingUserland()
                installer.install(upgrading = upgrading) { fraction, phase ->
                    stateFlow.value = InstallState.Installing(fraction, phase, upgrading)
                }
            }
        }
        stateFlow.value = when (outcome) {
            is BootstrapInstallResult.Success ->
                InstallState.Installed(outcome.sha256, outcome.upgraded)

            is BootstrapInstallResult.Failure ->
                InstallState.Failed(outcome.message, outcome.upgrading)
        }
    }

    fun openTerminal() {
        showTerminal = true
        if (!permissionAskedThisSession) {
            permissionAskedThisSession = true
            if (shouldRequestNotificationPermission(context)) {
                val launched = runCatching {
                    permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }.isSuccess
                if (launched) {
                    markNotificationPermissionAsked(context)
                }
            }
        }
    }

    if (showTerminal) {
        TerminalScreen(
            onExit = { showTerminal = false },
            onLastSessionExited = {
                // If the last shell exits, start fresh at Chat.
                shellGeneration += 1
                showTerminal = false
            },
            modifier = Modifier.fillMaxSize(),
        )
    } else {
        shellStateHolder.SaveableStateProvider("shell-$shellGeneration") {
            AppShell(
                installState = installState,
                onRetry = { attempt += 1 },
                onOpenTerminal = { openTerminal() },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private const val WORKSPACE_PREFS = "workspace_ui"
private const val KEY_NOTIFICATION_ASKED = "notification_permission_asked"

private fun shouldRequestNotificationPermission(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    val granted = context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    if (granted) return false
    return !workspacePrefs(context).getBoolean(KEY_NOTIFICATION_ASKED, false)
}

private fun markNotificationPermissionAsked(context: Context) {
    workspacePrefs(context).edit().putBoolean(KEY_NOTIFICATION_ASKED, true).apply()
}

private fun workspacePrefs(context: Context) =
    context.applicationContext.getSharedPreferences(WORKSPACE_PREFS, Context.MODE_PRIVATE)
