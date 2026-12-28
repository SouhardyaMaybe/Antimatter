package me.shadow.antimatter.ui

import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import me.shadow.antimatter.workspace.ProjectsPanel

/** Result of the bundled userland check/install flow. */
sealed interface InstallState {
    data object Preparing : InstallState
    data class Installing(
        val fraction: Float,
        val phase: String,
        val upgrading: Boolean,
    ) : InstallState
    data class Installed(val sha256: String, val upgraded: Boolean) : InstallState
    data class Failed(val message: String, val upgrading: Boolean) : InstallState
    data class Unsupported(val message: String) : InstallState
}

private enum class ShellDestination { CHAT, PROJECTS, SETTINGS }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppShell(
    installState: InstallState,
    onRetry: () -> Unit,
    onOpenTerminal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var destinationName by rememberSaveable { mutableStateOf(ShellDestination.CHAT.name) }
    val destination = ShellDestination.entries.firstOrNull { it.name == destinationName }
        ?: ShellDestination.CHAT
    var aboutOpen by rememberSaveable { mutableStateOf(false) }

    fun closeDrawer() {
        scope.launch { drawerState.close() }
    }

    fun navigate(target: ShellDestination) {
        destinationName = target.name
        aboutOpen = false
        closeDrawer()
    }

    fun openTerminalFromDrawer() {
        closeDrawer()
        onOpenTerminal()
    }

    BackHandler(enabled = drawerState.isOpen) {
        closeDrawer()
    }
    BackHandler(
        enabled = destination == ShellDestination.SETTINGS && aboutOpen && !drawerState.isOpen,
    ) {
        aboutOpen = false
    }

    ModalNavigationDrawer(
        modifier = modifier,
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            ModalDrawerSheet {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp, bottom = 12.dp),
                ) {
                    Text(
                        text = "Antimatter",
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                    )
                    DrawerEntry(
                        label = "Conversations",
                        tag = "drawer_conversations",
                        selected = destination == ShellDestination.CHAT && !aboutOpen,
                        onClick = { navigate(ShellDestination.CHAT) },
                    )
                    DrawerEntry(
                        label = "Projects",
                        tag = "drawer_projects",
                        selected = destination == ShellDestination.PROJECTS,
                        onClick = { navigate(ShellDestination.PROJECTS) },
                    )
                    DrawerEntry(
                        label = "Terminal",
                        tag = "drawer_terminal",
                        selected = false,
                        onClick = { openTerminalFromDrawer() },
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .height(1.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant),
                    )
                    DrawerEntry(
                        label = "Settings",
                        tag = "drawer_settings",
                        selected = destination == ShellDestination.SETTINGS,
                        onClick = { navigate(ShellDestination.SETTINGS) },
                    )
                }
            }
        },
    ) {
        val title = when {
            destination == ShellDestination.SETTINGS && aboutOpen -> "About"
            destination == ShellDestination.SETTINGS -> "Settings"
            destination == ShellDestination.PROJECTS -> "Projects"
            else -> "Chat"
        }
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                AppTopBar(
                    title = title,
                    showBack = destination == ShellDestination.SETTINGS && aboutOpen,
                    onBack = { aboutOpen = false },
                    onMenu = { scope.launch { drawerState.open() } },
                    onOpenTerminal = onOpenTerminal,
                    onOpenProjects = { navigate(ShellDestination.PROJECTS) },
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding(),
            ) {
                InstallStatusBanner(installState = installState, onRetry = onRetry)
                when {
                    destination == ShellDestination.CHAT -> ChatScreen(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )

                    destination == ShellDestination.PROJECTS -> ProjectsPanel(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        onTerminalOpened = onOpenTerminal,
                    )

                    destination == ShellDestination.SETTINGS && aboutOpen -> AboutScreen(
                        installState = installState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )

                    else -> SettingsScreen(
                        onOpenAbout = { aboutOpen = true },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerEntry(
    label: String,
    tag: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppTopBar(
    title: String,
    showBack: Boolean,
    onBack: () -> Unit,
    onMenu: () -> Unit,
    onOpenTerminal: () -> Unit,
    onOpenProjects: () -> Unit,
) {
    TopAppBar(
        title = {
            Text(
                text = title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        navigationIcon = {
            if (showBack) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier
                        .testTag("nav_back")
                        .semantics { contentDescription = "Back to settings" },
                ) {
                    Text("←", fontSize = 22.sp)
                }
            } else {
                IconButton(
                    onClick = onMenu,
                    modifier = Modifier
                        .testTag("nav_menu")
                        .semantics { contentDescription = "Open navigation" },
                ) {
                    Text("☰", fontSize = 20.sp)
                }
            }
        },
        actions = {
            TextButton(
                onClick = onOpenTerminal,
                modifier = Modifier.testTag("top_terminal"),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Text("Terminal", maxLines = 1)
            }
            TextButton(
                onClick = onOpenProjects,
                modifier = Modifier.testTag("top_projects"),
                contentPadding = PaddingValues(horizontal = 8.dp),
            ) {
                Text("Projects", maxLines = 1)
            }
        },
    )
}

@Composable
private fun InstallStatusBanner(
    installState: InstallState,
    onRetry: () -> Unit,
) {
    when (installState) {
        is InstallState.Installed -> Unit
        is InstallState.Preparing -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "Preparing userland…",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        is InstallState.Installing -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "${installState.phase}…",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = { installState.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        is InstallState.Failed -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = (if (installState.upgrading) {
                        "Bootstrap update failed: "
                    } else {
                        "Bootstrap install failed: "
                    }) + installState.message,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Button(onClick = onRetry) {
                    Text("Retry")
                }
            }
        }

        is InstallState.Unsupported -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    text = installState.message,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ChatScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = "No conversations yet",
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Add a model provider",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "Connecting a model provider is planned for Phase 4. Chat is disabled until then.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.weight(1f))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = "",
                onValueChange = {},
                enabled = false,
                placeholder = { Text("Message Antimatter") },
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_input"),
                maxLines = 4,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = {},
                enabled = false,
                modifier = Modifier.testTag("chat_send"),
            ) {
                Text("Send")
            }
        }
    }
}

@Composable
private fun SettingsScreen(
    onOpenAbout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("open_about")
                .clickable(onClick = onOpenAbout),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "About",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "Version and userland information",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "›",
                    style = MaterialTheme.typography.titleLarge,
                )
            }
        }
    }
}

@Composable
private fun AboutScreen(
    installState: InstallState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val version = remember(context) { appVersionText(context) }
    val userlandHash = (installState as? InstallState.Installed)?.sha256

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text(
            text = "Antimatter",
            style = MaterialTheme.typography.titleLarge,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Text(
                    text = "Version",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = version,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("about_version"),
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Userland SHA-256",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (userlandHash != null) {
                    SelectionContainer {
                        Text(
                            text = userlandHash,
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("about_userland_hash"),
                        )
                    }
                } else {
                    Text(
                        text = "Not installed",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("about_userland_hash"),
                    )
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun appVersionText(context: Context): String {
    return runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            info.versionCode.toLong()
        }
        "${info.versionName ?: "unknown"} ($code)"
    }.getOrDefault("unknown")
}
