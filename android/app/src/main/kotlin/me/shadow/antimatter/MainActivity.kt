package me.shadow.antimatter

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.shadow.antimatter.runtime.BootstrapInstallResult
import me.shadow.antimatter.runtime.BootstrapInstaller
import me.shadow.antimatter.runtime.CommandRunner
import me.shadow.antimatter.runtime.Userland
import me.shadow.antimatter.ui.theme.AntimatterTheme
import me.shadow.antimatter.uniffi.hello

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AntimatterTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    AntimatterScreen()
                }
            }
        }
    }
}

private sealed interface InstallState {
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

@Composable
private fun AntimatterScreen() {
    val context = LocalContext.current
    val greeting = remember { hello() }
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
            }
        )
    }
    val state by stateFlow.collectAsState()
    var attempt by remember { mutableStateOf(0) }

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
    ) {
        Text(
            text = greeting,
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(modifier = Modifier.height(12.dp))
        when (val current = state) {
            is InstallState.Unsupported -> {
                Text(
                    text = current.message,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            is InstallState.Preparing -> {
                Text(
                    text = "Preparing userland…",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { 0f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is InstallState.Installing -> {
                Text(
                    text = "${current.phase}…",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { current.fraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            is InstallState.Failed -> {
                Text(
                    text = (if (current.upgrading) "Bootstrap update failed: " else "Bootstrap install failed: ") +
                        current.message,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { attempt += 1 }) {
                    Text("Retry")
                }
            }

            is InstallState.Installed -> {
                Text(
                    text = (if (current.upgraded) "Userland upgraded (" else "Userland ready (") +
                        "${current.sha256.take(12)}…)",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(modifier = Modifier.height(12.dp))
                CommandScreen(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun CommandScreen(modifier: Modifier = Modifier) {
    var command by remember { mutableStateOf("") }
    var output by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = command,
            onValueChange = { command = it },
            label = { Text("Command") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = {
                if (running || command.isBlank()) return@Button
                running = true
                output = "Running…"
                val commandToRun = command
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            CommandRunner.run(
                                command = listOf(
                                    "${Userland.PREFIX_BIN}/bash",
                                    "--noprofile",
                                    "--norc",
                                    "-c",
                                    commandToRun,
                                ),
                                environment = Userland.cleanEnvironment(),
                                workingDirectory = Userland.homeDir(),
                                timeoutMs = 30_000L,
                            )
                        }
                    }
                    output = result.fold(
                        onSuccess = { formatCommandResult(it) },
                        onFailure = {
                            "Failed to run command: ${it.message ?: it.javaClass.simpleName}"
                        },
                    )
                    running = false
                }
            },
            enabled = !running && command.isNotBlank(),
        ) {
            Text(if (running) "Running…" else "Run")
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = output,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        )
    }
}

private fun formatCommandResult(result: CommandRunner.Result): String {
    val body = result.output.let { if (it.endsWith("\n") || it.isEmpty()) it else "$it\n" }
    val status = if (result.timedOut) "[timed out]" else "[exit ${result.exitCode}]"
    return body + status
}
