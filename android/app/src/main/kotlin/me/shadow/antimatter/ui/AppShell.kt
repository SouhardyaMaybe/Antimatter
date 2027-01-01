package me.shadow.antimatter.ui

import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import me.shadow.antimatter.workspace.FileEditorScreen
import me.shadow.antimatter.workspace.FileExplorerScreen
import me.shadow.antimatter.workspace.ProjectsPanel
import java.io.File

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

private enum class ShellDestination { CHAT, RECENTS, PROJECTS, SETTINGS, ABOUT }

@Composable
fun AppShell(
    installState: InstallState,
    onRetry: () -> Unit,
    onOpenTerminal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var destinationName by rememberSaveable { mutableStateOf(ShellDestination.CHAT.name) }
    val destination = ShellDestination.entries.firstOrNull { it.name == destinationName }
        ?: ShellDestination.CHAT
    var openProjectPath by rememberSaveable { mutableStateOf<String?>(null) }
    var openEditorPath by rememberSaveable { mutableStateOf<String?>(null) }

    fun closeDrawer() {
        scope.launch { drawerState.close() }
    }

    fun openDrawer() {
        scope.launch { drawerState.open() }
    }

    fun navigate(target: ShellDestination) {
        destinationName = target.name
        openProjectPath = null
        openEditorPath = null
        closeDrawer()
    }

    BackHandler(enabled = drawerState.isOpen) {
        closeDrawer()
    }
    BackHandler(
        enabled = !drawerState.isOpen &&
            (destination == ShellDestination.ABOUT ||
                destination == ShellDestination.RECENTS ||
                destination == ShellDestination.SETTINGS ||
                (destination == ShellDestination.PROJECTS && openProjectPath == null)),
    ) {
        destinationName = when (destination) {
            ShellDestination.ABOUT -> ShellDestination.SETTINGS.name
            else -> ShellDestination.CHAT.name
        }
    }

    ModalNavigationDrawer(
        modifier = modifier,
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            AppDrawer(
                destination = destination,
                onNavigate = ::navigate,
            )
        },
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding(),
            ) {
                InstallStatusBanner(installState = installState, onRetry = onRetry)
                val project = openProjectPath?.let { File(it) }?.takeIf { it.isDirectory }
                val editorFile = openEditorPath?.let { File(it) }?.takeIf { it.isFile }
                when {
                    destination == ShellDestination.PROJECTS &&
                        project != null &&
                        editorFile != null -> FileEditorScreen(
                            project = project,
                            file = editorFile,
                            onBack = { openEditorPath = null },
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )

                    destination == ShellDestination.PROJECTS && project != null -> FileExplorerScreen(
                        project = project,
                        onBack = {
                            openEditorPath = null
                            openProjectPath = null
                        },
                        onOpenFile = { file -> openEditorPath = file.absolutePath },
                        onTerminalOpened = onOpenTerminal,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )

                    destination == ShellDestination.CHAT -> ChatScreen(
                        onOpenDrawer = ::openDrawer,
                        onNavigate = ::navigate,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )

                    destination == ShellDestination.RECENTS -> RecentsScreen(
                        onBack = { destinationName = ShellDestination.CHAT.name },
                        onNewChat = { destinationName = ShellDestination.CHAT.name },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )

                    destination == ShellDestination.PROJECTS -> ProjectsPanel(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        onOpenDrawer = ::openDrawer,
                        onOpenProject = { dir ->
                            openEditorPath = null
                            openProjectPath = dir.absolutePath
                        },
                        onTerminalOpened = onOpenTerminal,
                    )

                    destination == ShellDestination.ABOUT -> AboutScreen(
                        installState = installState,
                        onBack = { destinationName = ShellDestination.SETTINGS.name },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    )

                    else -> SettingsScreen(
                        onOpenDrawer = ::openDrawer,
                        onOpenAbout = { destinationName = ShellDestination.ABOUT.name },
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
private fun AppDrawer(
    destination: ShellDestination,
    onNavigate: (ShellDestination) -> Unit,
) {
    ModalDrawerSheet(
        modifier = Modifier.testTag("app_drawer"),
        drawerContainerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .padding(vertical = 12.dp),
        ) {
            Text(
                text = "Antimatter",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 4.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Recents",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { onNavigate(ShellDestination.RECENTS) },
                    modifier = Modifier.testTag("drawer_view_all"),
                ) {
                    Text("View all")
                }
            }
            Text(
                text = "No recent conversations",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 6.dp)
                    .testTag("drawer_recents"),
            )
            Spacer(modifier = Modifier.height(8.dp))
            ListDivider()
            Spacer(modifier = Modifier.height(8.dp))
            ListRow(
                title = "Projects",
                leadingIcon = AppIconKind.FOLDER,
                selected = destination == ShellDestination.PROJECTS,
                modifier = Modifier.testTag("drawer_projects"),
                onClick = { onNavigate(ShellDestination.PROJECTS) },
            )
            Spacer(modifier = Modifier.weight(1f))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundIconButton(
                    tag = "drawer_settings",
                    contentDescription = "Settings",
                    icon = AppIconKind.SETTINGS,
                    onClick = { onNavigate(ShellDestination.SETTINGS) },
                    containerColor = if (destination == ShellDestination.SETTINGS ||
                        destination == ShellDestination.ABOUT
                    ) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                )
                Spacer(modifier = Modifier.weight(1f))
                RoundIconButton(
                    tag = "drawer_new_chat",
                    contentDescription = "New chat",
                    icon = AppIconKind.PLUS,
                    onClick = { onNavigate(ShellDestination.CHAT) },
                    size = 48.dp,
                    containerColor = MaterialTheme.colorScheme.primary,
                    tint = MaterialTheme.colorScheme.onPrimary,
                )
            }
        }
    }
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
private fun ChatScreen(
    onOpenDrawer: () -> Unit,
    onNavigate: (ShellDestination) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = "Chat",
            navigationIcon = AppIconKind.MENU,
            navigationTag = "nav_menu",
            navigationDescription = "Open navigation",
            onNavigation = onOpenDrawer,
            menuActions = listOf(
                HeaderMenuAction(
                    label = "Projects",
                    tag = "chat_menu_projects",
                    onClick = { onNavigate(ShellDestination.PROJECTS) },
                ),
                HeaderMenuAction(
                    label = "Settings",
                    tag = "chat_menu_settings",
                    onClick = { onNavigate(ShellDestination.SETTINGS) },
                ),
            ),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 32.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        ) {
            AppIcon(
                kind = AppIconKind.CHAT,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                iconSize = 46.dp,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "No conversations yet",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Add a model provider in a future update to start chatting.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun RecentsScreen(
    onBack: () -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = "Recents",
            navigationIcon = AppIconKind.BACK,
            navigationTag = "nav_back",
            navigationDescription = "Back to chat",
            onNavigation = onBack,
            menuActions = listOf(
                HeaderMenuAction(
                    label = "New chat",
                    tag = "recents_new_chat",
                    onClick = onNewChat,
                ),
            ),
        )
        ScreenEmptyState(
            icon = AppIconKind.CHAT,
            title = "No conversations",
            message = "Conversations will appear here once chat is available.",
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        )
    }
}

@Composable
private fun SettingsScreen(
    onOpenDrawer: () -> Unit,
    onOpenAbout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = "Settings",
            navigationIcon = AppIconKind.MENU,
            navigationTag = "nav_menu",
            navigationDescription = "Open navigation",
            onNavigation = onOpenDrawer,
            menuActions = listOf(
                HeaderMenuAction(
                    label = "About",
                    tag = "settings_menu_about",
                    onClick = onOpenAbout,
                ),
            ),
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            ListRow(
                title = "About",
                subtitle = "Version and userland information",
                leadingIcon = AppIconKind.INFO,
                modifier = Modifier
                    .testTag("open_about")
                    .clickable(onClick = onOpenAbout),
                trailing = {
                    AppIcon(
                        kind = AppIconKind.CHEVRON_RIGHT,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            )
            ListDivider()
        }
    }
}

@Composable
private fun AboutScreen(
    installState: InstallState,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val version = remember(context) { appVersionText(context) }
    val userlandHash = (installState as? InstallState.Installed)?.sha256

    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = "About",
            navigationIcon = AppIconKind.BACK,
            navigationTag = "nav_back",
            navigationDescription = "Back to settings",
            onNavigation = onBack,
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
        ) {
            Text(
                text = "Antimatter",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Version",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = version,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.testTag("about_version"),
            )
            Spacer(modifier = Modifier.height(20.dp))
            Text(
                text = "Userland SHA-256",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            if (userlandHash != null) {
                SelectionContainer {
                    Text(
                        text = userlandHash,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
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
