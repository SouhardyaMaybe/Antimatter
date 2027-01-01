package me.shadow.antimatter.workspace

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.shadow.antimatter.terminal.TerminalRepository
import me.shadow.antimatter.ui.AppIcon
import me.shadow.antimatter.ui.AppIconKind
import me.shadow.antimatter.ui.AppTopHeader
import me.shadow.antimatter.ui.HeaderMenuAction
import me.shadow.antimatter.ui.IconTapTarget
import me.shadow.antimatter.ui.InlineMessage
import me.shadow.antimatter.ui.ListDivider
import me.shadow.antimatter.ui.ListRow
import me.shadow.antimatter.ui.ScreenEmptyState
import java.io.File

@Composable
fun ProjectsPanel(
    modifier: Modifier = Modifier,
    onOpenDrawer: () -> Unit = {},
    onOpenProject: (File) -> Unit = {},
    onTerminalOpened: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()

    var projects by remember { mutableStateOf<List<File>>(emptyList()) }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var pendingExportPath by rememberSaveable { mutableStateOf<String?>(null) }
    var lastExportUri by remember { mutableStateOf<Uri?>(null) }
    var newProjectOpen by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<File?>(null) }
    var deleteTarget by remember { mutableStateOf<File?>(null) }

    fun setMessage(message: String, error: Boolean = false) {
        status = message
        isError = error
    }

    LaunchedEffect(refresh) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                Pair(
                    ProjectTransfer.listProjects(),
                    ProjectTransfer.lastExportTreeUri(appContext),
                )
            }
        }
        loaded.onSuccess { (list, uri) ->
            projects = list
            lastExportUri = uri
        }.onFailure { error ->
            projects = emptyList()
            setMessage(
                "Cannot read projects: ${error.message ?: error.javaClass.simpleName}",
                error = true,
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.importFromTreeUri(appContext, uri) }
            }
            outcome.onSuccess { result ->
                setMessage(
                    "Imported ${result.projectDir.name} " +
                        "(${result.files} files, ${result.directories} folders)",
                )
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Import failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val projectPath = pendingExportPath
        pendingExportPath = null
        val project = projectPath?.let { File(it) }
        if (project == null || !project.isDirectory) {
            setMessage("No project selected for export", error = true)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.exportToTreeUri(appContext, uri, project) }
            }
            outcome.onSuccess { result ->
                setMessage(
                    "Exported ${project.name} as ${result.destinationName} " +
                        "(${result.files} files, ${result.directories} folders)",
                )
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Export failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun createProject(rawName: String) {
        newProjectOpen = false
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.createProject(rawName) }
            }
            outcome.onSuccess { dir ->
                setMessage("Created project ${dir.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Create failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun quickExport(project: File) {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    ProjectTransfer.exportAgain(appContext, project)
                        ?: error("No export folder remembered; use Export first")
                }
            }
            outcome.onSuccess { result ->
                setMessage(
                    "Exported ${project.name} as ${result.destinationName} " +
                        "(${result.files} files, ${result.directories} folders)",
                )
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Export failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun openTerminal(project: File?) {
        if (project == null) {
            onTerminalOpened()
            return
        }
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                TerminalRepository.openProject(appContext, project.name, project.absolutePath)
            }
            if (ok) {
                onTerminalOpened()
            } else {
                setMessage(
                    TerminalRepository.state.value.error ?: "Could not open terminal",
                    error = true,
                )
            }
        }
    }

    fun renameProject(project: File, newName: String) {
        renameTarget = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.renameProject(project, newName) }
            }
            outcome.onSuccess { renamed ->
                setMessage("Renamed project to ${renamed.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Rename failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun deleteProject(project: File) {
        deleteTarget = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.deleteProject(project) }
            }
            outcome.onSuccess {
                setMessage("Deleted project ${project.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Delete failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = "Projects",
            navigationIcon = AppIconKind.MENU,
            navigationTag = "nav_menu",
            navigationDescription = "Open navigation",
            onNavigation = onOpenDrawer,
            menuActions = listOf(
                HeaderMenuAction(
                    label = "New project",
                    tag = "projects_new_project",
                    onClick = { newProjectOpen = true },
                ),
                HeaderMenuAction(
                    label = "Import folder…",
                    tag = "projects_import",
                    onClick = { importLauncher.launch(null) },
                ),
                HeaderMenuAction(
                    label = "Open terminal",
                    tag = "projects_open_terminal",
                    onClick = { openTerminal(null) },
                ),
            ),
        )
        status?.let { message ->
            InlineMessage(text = message, isError = isError)
        }
        if (projects.isEmpty()) {
            ScreenEmptyState(
                icon = AppIconKind.FOLDER,
                title = "No projects yet",
                message = "Create a project or import a folder from the menu.",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                projects.forEach { project ->
                    ProjectRow(
                        project = project,
                        canQuickExport = lastExportUri != null,
                        onOpen = { onOpenProject(project) },
                        onOpenTerminal = { openTerminal(project) },
                        onExport = {
                            pendingExportPath = project.absolutePath
                            exportLauncher.launch(null)
                        },
                        onQuickExport = { quickExport(project) },
                        onRename = { renameTarget = project },
                        onDelete = { deleteTarget = project },
                    )
                    ListDivider()
                }
            }
        }
    }

    if (newProjectOpen) {
        NameEntryDialog(
            title = "New project",
            label = "Project name",
            initialValue = "",
            inputTag = "project_name_input",
            confirmTag = "project_create",
            confirmLabel = "Create",
            onDismiss = { newProjectOpen = false },
            onConfirm = { createProject(it) },
        )
    }

    renameTarget?.let { project ->
        NameEntryDialog(
            title = "Rename project",
            label = "Project name",
            initialValue = project.name,
            inputTag = "rename_project_input",
            confirmTag = "rename_project_save",
            confirmLabel = "Save",
            onDismiss = { renameTarget = null },
            onConfirm = { renameProject(project, it) },
        )
    }

    deleteTarget?.let { project ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete project?") },
            text = {
                Text(
                    "Delete \"${project.name}\" and all of its files? " +
                        "This cannot be undone.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { deleteProject(project) },
                    modifier = Modifier.testTag("delete_project_confirm_button"),
                ) {
                    Text(
                        text = "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { deleteTarget = null },
                    modifier = Modifier.testTag("delete_project_cancel"),
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun ProjectRow(
    project: File,
    canQuickExport: Boolean,
    onOpen: () -> Unit,
    onOpenTerminal: () -> Unit,
    onExport: () -> Unit,
    onQuickExport: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    ListRow(
        title = project.name,
        subtitle = "Project",
        leadingIcon = AppIconKind.FOLDER,
        modifier = Modifier.testTag("project_row_${project.name}"),
        onClick = onOpen,
        trailing = {
            Box {
                IconTapTarget(
                    tag = "project_menu_${project.name}",
                    contentDescription = "Project actions",
                    icon = AppIconKind.MORE,
                    onClick = { menuOpen = true },
                )
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Open terminal") },
                        onClick = {
                            menuOpen = false
                            onOpenTerminal()
                        },
                        modifier = Modifier.testTag("project_action_terminal"),
                    )
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                        modifier = Modifier.testTag("project_action_rename"),
                    )
                    DropdownMenuItem(
                        text = { Text("Export…") },
                        onClick = {
                            menuOpen = false
                            onExport()
                        },
                        modifier = Modifier.testTag("project_action_export"),
                    )
                    if (canQuickExport) {
                        DropdownMenuItem(
                            text = { Text("Quick export") },
                            onClick = {
                                menuOpen = false
                                onQuickExport()
                            },
                            modifier = Modifier.testTag("project_action_quick_export"),
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Delete",
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                        modifier = Modifier.testTag("project_action_delete"),
                    )
                }
            }
        },
    )
}

@Composable
fun FileExplorerScreen(
    project: File,
    onBack: () -> Unit,
    onOpenFile: (File) -> Unit,
    onTerminalOpened: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    var currentDir by rememberSaveable(project.absolutePath) { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var refresh by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var createFolderDialog by remember { mutableStateOf(false) }
    var createFileDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<File?>(null) }
    var deleteTarget by remember { mutableStateOf<File?>(null) }
    var moveTarget by remember { mutableStateOf<File?>(null) }
    var directories by remember { mutableStateOf<List<String>>(emptyList()) }

    fun setMessage(message: String, error: Boolean = false) {
        status = message
        isError = error
    }

    LaunchedEffect(project.absolutePath, currentDir, refresh) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching { ProjectTransfer.listChildren(project, currentDir) }
        }
        loaded.onSuccess { entries = it }
            .onFailure { error ->
                entries = emptyList()
                setMessage(
                    "Cannot open folder: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
    }

    fun goBack() {
        if (currentDir.isNotEmpty()) {
            currentDir = currentDir.substringBeforeLast('/', "")
            status = null
        } else {
            onBack()
        }
    }

    fun openEntry(entry: File) {
        if (entry.isDirectory) {
            currentDir = runCatching { ProjectTransfer.relativePathOf(project, entry) }
                .getOrDefault(entry.name)
            status = null
        } else {
            scope.launch {
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { ProjectTransfer.readTextFile(entry) }
                }
                outcome.onSuccess { onOpenFile(entry) }
                    .onFailure { error ->
                        setMessage(
                            error.message ?: "Cannot open ${entry.name}",
                            error = true,
                        )
                    }
            }
        }
    }

    fun createEntry(name: String, directory: Boolean) {
        createFileDialog = false
        createFolderDialog = false
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.createEntry(project, currentDir, name, directory) }
            }
            outcome.onSuccess { created ->
                setMessage("Created ${created.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Create failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun renameEntry(entry: File, newName: String) {
        renameTarget = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.renameEntry(project, entry, newName) }
            }
            outcome.onSuccess { renamed ->
                setMessage("Renamed to ${renamed.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Rename failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun deleteEntry(entry: File) {
        deleteTarget = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.deleteEntry(project, entry) }
            }
            outcome.onSuccess {
                setMessage("Deleted ${entry.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Delete failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun openMoveDialog(entry: File) {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.listDirectories(project) }
            }
            outcome.onSuccess {
                directories = it
                moveTarget = entry
            }.onFailure { error ->
                setMessage(
                    "Cannot list folders: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun moveEntry(entry: File, targetDir: String) {
        moveTarget = null
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.moveEntry(project, entry, targetDir) }
            }
            outcome.onSuccess { moved ->
                setMessage("Moved ${moved.name}")
                refresh += 1
            }.onFailure { error ->
                setMessage(
                    "Move failed: ${error.message ?: error.javaClass.simpleName}",
                    error = true,
                )
            }
        }
    }

    fun shareEntry(entry: File) {
        if (!ProjectTransfer.shareFile(appContext, entry)) {
            setMessage("No app can share ${entry.name}", error = true)
        }
    }

    fun openTerminalHere() {
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                TerminalRepository.openProject(appContext, project.name, project.absolutePath)
            }
            if (ok) {
                onTerminalOpened()
            } else {
                setMessage(
                    TerminalRepository.state.value.error ?: "Could not open terminal",
                    error = true,
                )
            }
        }
    }

    BackHandler { goBack() }

    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = if (currentDir.isEmpty()) project.name else currentDir.substringAfterLast('/'),
            navigationIcon = AppIconKind.BACK,
            navigationTag = "explorer_back",
            navigationDescription = "Back",
            onNavigation = { goBack() },
            menuActions = listOf(
                HeaderMenuAction(
                    label = "New file",
                    tag = "explorer_new_file",
                    onClick = { createFileDialog = true },
                ),
                HeaderMenuAction(
                    label = "New folder",
                    tag = "explorer_new_folder",
                    onClick = { createFolderDialog = true },
                ),
                HeaderMenuAction(
                    label = "Open terminal",
                    tag = "explorer_open_terminal",
                    onClick = { openTerminalHere() },
                ),
            ),
        )
        Text(
            text = if (currentDir.isEmpty()) project.name else "${project.name}/$currentDir",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .testTag("explorer_path"),
        )
        status?.let { message ->
            InlineMessage(text = message, isError = isError)
        }
        if (entries.isEmpty()) {
            ScreenEmptyState(
                icon = AppIconKind.FOLDER,
                title = "Empty folder",
                message = "Create a file or folder from the menu.",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
            ) {
                entries.forEach { entry ->
                    EntryRow(
                        entry = entry,
                        onOpen = { openEntry(entry) },
                        onRename = { renameTarget = entry },
                        onMove = { openMoveDialog(entry) },
                        onShare = { shareEntry(entry) },
                        onDelete = { deleteTarget = entry },
                    )
                    ListDivider()
                }
            }
        }
    }

    if (createFileDialog) {
        NameEntryDialog(
            title = "New file",
            label = "File name",
            initialValue = "",
            inputTag = "create_file_input",
            confirmTag = "create_file_save",
            confirmLabel = "Create",
            onDismiss = { createFileDialog = false },
            onConfirm = { createEntry(it, directory = false) },
        )
    }
    if (createFolderDialog) {
        NameEntryDialog(
            title = "New folder",
            label = "Folder name",
            initialValue = "",
            inputTag = "create_folder_input",
            confirmTag = "create_folder_save",
            confirmLabel = "Create",
            onDismiss = { createFolderDialog = false },
            onConfirm = { createEntry(it, directory = true) },
        )
    }

    renameTarget?.let { entry ->
        NameEntryDialog(
            title = "Rename",
            label = "Name",
            initialValue = entry.name,
            inputTag = "rename_entry_input",
            confirmTag = "rename_entry_save",
            confirmLabel = "Save",
            onDismiss = { renameTarget = null },
            onConfirm = { renameEntry(entry, it) },
        )
    }

    deleteTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete ${entry.name}?") },
            text = {
                Text(
                    if (entry.isDirectory) {
                        "This deletes the folder and everything inside it. This cannot be undone."
                    } else {
                        "This file will be deleted. This cannot be undone."
                    },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { deleteEntry(entry) },
                    modifier = Modifier.testTag("delete_entry_confirm_button"),
                ) {
                    Text(
                        text = "Delete",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { deleteTarget = null },
                    modifier = Modifier.testTag("delete_entry_cancel"),
                ) {
                    Text("Cancel")
                }
            },
        )
    }

    moveTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { moveTarget = null },
            title = { Text("Move ${entry.name}") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                ) {
                    directories.forEach { dir ->
                        val tag = if (dir.isEmpty()) {
                            "move_target_root"
                        } else {
                            "move_target_${dir.replace('/', '_')}"
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { moveEntry(entry, dir) }
                                .testTag(tag)
                                .padding(vertical = 12.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AppIcon(
                                kind = AppIconKind.FOLDER,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                iconSize = 20.dp,
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = if (dir.isEmpty()) "Project root" else dir,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { moveTarget = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun EntryRow(
    entry: File,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    ListRow(
        title = entry.name,
        leadingIcon = if (entry.isDirectory) AppIconKind.FOLDER else AppIconKind.FILE,
        modifier = Modifier.testTag("explorer_entry_${entry.name}"),
        onClick = onOpen,
        trailing = {
            Box {
                IconTapTarget(
                    tag = "entry_menu_${entry.name}",
                    contentDescription = "File actions",
                    icon = AppIconKind.MORE,
                    onClick = { menuOpen = true },
                )
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                        modifier = Modifier.testTag("entry_action_rename"),
                    )
                    DropdownMenuItem(
                        text = { Text("Move") },
                        onClick = {
                            menuOpen = false
                            onMove()
                        },
                        modifier = Modifier.testTag("entry_action_move"),
                    )
                    if (!entry.isDirectory) {
                        DropdownMenuItem(
                            text = { Text("Share") },
                            onClick = {
                                menuOpen = false
                                onShare()
                            },
                            modifier = Modifier.testTag("entry_action_share"),
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = "Delete",
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                        modifier = Modifier.testTag("entry_action_delete"),
                    )
                }
            }
        },
    )
}

@Composable
fun FileEditorScreen(
    project: File,
    file: File,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var savedText by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val dirty = text != savedText

    LaunchedEffect(project.absolutePath, file.absolutePath) {
        loading = true
        error = null
        val outcome = withContext(Dispatchers.IO) {
            runCatching { ProjectTransfer.readTextFile(file) }
        }
        outcome.onSuccess { content ->
            text = content.text
            savedText = content.text
        }.onFailure { failure ->
            error = failure.message ?: "Cannot open ${file.name}"
        }
        loading = false
    }

    fun save() {
        if (saving || loading || error != null) return
        val content = text
        saving = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.writeTextFile(file, content) }
            }
            saving = false
            outcome.onSuccess {
                savedText = content
                status = "Saved"
                isError = false
            }.onFailure { failure ->
                status = "Save failed: ${failure.message ?: failure.javaClass.simpleName}"
                isError = true
            }
        }
    }

    fun attemptLeave() {
        if (dirty) confirmDiscard = true else onBack()
    }

    BackHandler { attemptLeave() }

    Column(modifier = modifier.fillMaxSize()) {
        AppTopHeader(
            title = file.name,
            navigationIcon = AppIconKind.BACK,
            navigationTag = "editor_back",
            navigationDescription = "Back",
            onNavigation = { attemptLeave() },
            menuActions = listOf(
                HeaderMenuAction(
                    label = if (saving) "Saving…" else "Save",
                    tag = "editor_save",
                    enabled = !loading && error == null && !saving,
                    onClick = { save() },
                ),
                HeaderMenuAction(
                    label = "Share",
                    tag = "editor_share",
                    enabled = error == null,
                    onClick = {
                        if (!ProjectTransfer.shareFile(context.applicationContext, file)) {
                            status = "No app can share ${file.name}"
                            isError = true
                        }
                    },
                ),
            ),
        )
        Text(
            text = if (dirty) "${project.name} • Unsaved changes" else project.name,
            style = MaterialTheme.typography.bodySmall,
            color = if (dirty) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .testTag("editor_status"),
        )
        status?.let { message ->
            InlineMessage(text = message, isError = isError)
        }
        when {
            loading -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Opening…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            error != null -> ScreenEmptyState(
                icon = AppIconKind.FILE,
                title = "Cannot open file",
                message = error ?: "",
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )

            else -> BasicTextField(
                value = text,
                onValueChange = { text = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("editor_text"),
                textStyle = TextStyle(
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onBackground,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            )
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard changes?") },
            text = { Text("Your edits to ${file.name} have not been saved.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDiscard = false
                        onBack()
                    },
                    modifier = Modifier.testTag("editor_discard"),
                ) {
                    Text(
                        text = "Discard",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmDiscard = false },
                    modifier = Modifier.testTag("editor_keep_editing"),
                ) {
                    Text("Keep editing")
                }
            },
        )
    }
}

@Composable
private fun NameEntryDialog(
    title: String,
    label: String,
    initialValue: String,
    inputTag: String,
    confirmTag: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(label) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag(inputTag),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(value) },
                enabled = value.isNotBlank(),
                modifier = Modifier.testTag(confirmTag),
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
