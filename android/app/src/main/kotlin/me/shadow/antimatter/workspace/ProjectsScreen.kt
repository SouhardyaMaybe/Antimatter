package me.shadow.antimatter.workspace

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.shadow.antimatter.terminal.TerminalRepository
import java.io.File

@Composable
fun ProjectsPanel(
    modifier: Modifier = Modifier,
    onTerminalOpened: () -> Unit,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()

    var projects by remember { mutableStateOf<List<File>>(emptyList()) }
    var newName by rememberSaveable { mutableStateOf("") }
    var status by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var pendingExportPath by rememberSaveable { mutableStateOf<String?>(null) }
    var lastExportUri by remember { mutableStateOf<Uri?>(null) }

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

    fun createProject() {
        val rawName = newName
        if (rawName.isBlank()) {
            setMessage("Enter a project name", error = true)
            return
        }
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching { ProjectTransfer.createProject(rawName) }
            }
            outcome.onSuccess { dir ->
                newName = ""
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
                        ?: error("No export folder remembered; use Export… first")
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

    fun openTerminal(project: File) {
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

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Text("Projects", style = MaterialTheme.typography.titleMedium)
        Text(
            "Projects live in app-private storage. Use Android's folder picker to import or export.",
            style = MaterialTheme.typography.bodySmall,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text("New project") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Button(onClick = { createProject() }) {
                Text("Create")
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = { importLauncher.launch(null) }) {
                Text("Import folder…")
            }
            Text(
                text = if (lastExportUri != null) {
                    "Export folder remembered"
                } else {
                    "No export folder yet"
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        status?.let { message ->
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = message,
                color = if (isError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        if (projects.isEmpty()) {
            Text(
                "No projects yet. Create one or import a folder.",
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            for (project in projects) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Text(project.name, style = MaterialTheme.typography.titleSmall)
                        Text(project.absolutePath, style = MaterialTheme.typography.bodySmall)
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(onClick = { openTerminal(project) }) {
                                Text("Terminal")
                            }
                            TextButton(
                                onClick = {
                                    pendingExportPath = project.absolutePath
                                    exportLauncher.launch(null)
                                },
                            ) {
                                Text("Export…")
                            }
                            if (lastExportUri != null) {
                                TextButton(onClick = { quickExport(project) }) {
                                    Text("Quick export")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
