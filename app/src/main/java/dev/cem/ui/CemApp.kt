package dev.cem.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.cem.ui.components.RepositoryErrorBanner
import dev.cem.ui.screens.DiagnosticsScreen
import dev.cem.ui.screens.ExtensionsScreen
import dev.cem.ui.screens.HomeScreen
import dev.cem.probe.R
import dev.cem.ui.screens.ImportScreen
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private val ZIP_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
)

private enum class Destination(
    val titleRes: Int,
    val labelRes: Int,
) {
    HOME(R.string.home_heading, R.string.nav_home),
    EXTENSIONS(R.string.extensions_title, R.string.nav_extensions),
    DIAGNOSTICS(R.string.diagnostics_title, R.string.nav_diagnostics),
}

private fun Destination.icon(): ImageVector = when (this) {
    Destination.HOME -> Icons.Filled.Home
    Destination.EXTENSIONS -> Icons.AutoMirrored.Filled.List
    Destination.DIAGNOSTICS -> Icons.Filled.Build
}

@Composable
internal fun CemApp(
    installRequests: StateFlow<Long>,
    manageRequests: StateFlow<Long>,
    startInExtensions: Boolean = false,
    viewModel: CemViewModel = viewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    val extensions by viewModel.extensions.collectAsStateWithLifecycle()
    val host by viewModel.host.collectAsStateWithLifecycle()
    val repositoryError by viewModel.error.collectAsStateWithLifecycle()
    val importState by viewModel.importState.collectAsStateWithLifecycle()
    val busyIds by viewModel.busyIds.collectAsStateWithLifecycle()
    val chrome by viewModel.chrome.collectAsStateWithLifecycle()
    val exporting by viewModel.exporting.collectAsStateWithLifecycle()
    val exportFeedback by viewModel.exportFeedback.collectAsStateWithLifecycle()
    val installRequestCount by installRequests.collectAsStateWithLifecycle()
    val manageRequestCount by manageRequests.collectAsStateWithLifecycle()

    var destination by rememberSaveable {
        mutableStateOf(if (startInExtensions) Destination.EXTENSIONS else Destination.HOME)
    }
    var pendingUpdateId by rememberSaveable { mutableStateOf<String?>(null) }
    var importPickerOpen by remember { mutableStateOf(false) }

    val importUpdateId = when (val state = importState) {
        is ImportUiState.Ready -> state.preview.updateId
        is ImportUiState.Submitting -> state.preview.updateId
        else -> null
    }
    val existingGrants: Set<String> = importUpdateId
        ?.let { id -> extensions.firstOrNull { it.id == id }?.grantedPermissions }
        .orEmpty()

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val updateId = pendingUpdateId
        pendingUpdateId = null
        importPickerOpen = false
        if (uri == null) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.import_no_selection))
            }
        } else {
            viewModel.prepare(uri, isDirectory = false, updateId = updateId)
        }
    }

    val directoryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        importPickerOpen = false
        if (uri == null) {
            scope.launch {
                snackbarHostState.showSnackbar(context.getString(R.string.import_no_selection))
            }
        } else {
            viewModel.prepare(uri, isDirectory = true, updateId = null)
        }
    }

    val exportPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json"),
    ) { uri: Uri? ->
        if (uri == null) {
            scope.launch {
                snackbarHostState.showSnackbar(
                    context.getString(R.string.diagnostics_export_cancelled),
                )
            }
        } else {
            viewModel.exportDiagnostics(uri)
        }
    }

    fun openZipPicker(updateId: String?) {
        if (viewModel.isImportBusy() || importPickerOpen) {
            viewModel.notifyImportBusy()
            return
        }
        pendingUpdateId = updateId
        importPickerOpen = true
        zipPicker.launch(ZIP_MIME_TYPES)
    }

    fun openDirectoryPicker() {
        if (viewModel.isImportBusy() || importPickerOpen) {
            viewModel.notifyImportBusy()
            return
        }
        importPickerOpen = true
        directoryPicker.launch(null)
    }

    LaunchedEffect(installRequestCount) {
        if (installRequestCount > 0L) {
            openZipPicker(null)
        }
    }

    LaunchedEffect(manageRequestCount) {
        if (manageRequestCount > 0L) {
            destination = Destination.EXTENSIONS
        }
    }

    LaunchedEffect(viewModel, snackbarHostState) {
        viewModel.events.collect { event ->
            when (event) {
                is UiEvent.Message -> scope.launch {
                    snackbarHostState.showSnackbar(event.text)
                }
                UiEvent.ShowExtensions -> destination = Destination.EXTENSIONS
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (importState is ImportUiState.Idle) {
            Scaffold(
                topBar = {
                    CemTopBar(destination = destination, onRefresh = viewModel::refreshAll)
                },
                bottomBar = {
                    CemBottomBar(
                        destination = destination,
                        onSelect = { destination = it },
                    )
                },
            ) { innerPadding ->
                Column(
                    modifier = Modifier
                        .padding(innerPadding)
                        .fillMaxSize(),
                ) {
                    if (repositoryError != null) {
                        RepositoryErrorBanner(
                            text = repositoryError!!,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                    Box(modifier = Modifier.weight(1f)) {
                        when (destination) {
                            Destination.HOME -> HomeScreen(
                                host = host,
                                chrome = chrome,
                                extensions = extensions,
                                onInstallZip = { openZipPicker(null) },
                                onImportDirectory = { openDirectoryPicker() },
                                onManageExtensions = { destination = Destination.EXTENSIONS },
                                onDiagnostics = { destination = Destination.DIAGNOSTICS },
                            )
                            Destination.EXTENSIONS -> ExtensionsScreen(
                                extensions = extensions,
                                host = host,
                                busyIds = busyIds,
                                onInstallZip = { openZipPicker(null) },
                                onImportDirectory = { openDirectoryPicker() },
                                onToggle = viewModel::setEnabled,
                                onUpdate = { extension -> openZipPicker(extension.id) },
                                onRevoke = viewModel::revokeStorage,
                                onUninstall = viewModel::uninstall,
                            )
                            Destination.DIAGNOSTICS -> DiagnosticsScreen(
                                host = host,
                                chrome = chrome,
                                extensions = extensions,
                                repositoryError = repositoryError,
                                exporting = exporting,
                                exportFeedback = exportFeedback,
                                onExport = {
                                    val stamp = DateTimeFormatter
                                        .ofPattern("yyyyMMdd-HHmmss")
                                        .withZone(ZoneId.systemDefault())
                                        .format(Instant.now())
                                    exportPicker.launch(
                                        context.getString(
                                            R.string.diagnostics_export_file_name,
                                            stamp,
                                        ),
                                    )
                                },
                            )
                        }
                    }
                }
            }
        } else {
            ImportScreen(
                state = importState,
                repositoryError = repositoryError,
                existingGrants = existingGrants,
                onToggleGrant = viewModel::toggleGrant,
                onSelectAll = viewModel::selectAllGrants,
                onConfirm = viewModel::confirmImport,
                onCancel = viewModel::cancelImport,
                onRetry = { isDirectory, updateId ->
                    if (isDirectory) openDirectoryPicker() else openZipPicker(updateId)
                },
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(16.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CemTopBar(destination: Destination, onRefresh: () -> Unit) {
    TopAppBar(
        title = {
            Column {
                Text(
                    text = stringResource(destination.titleRes),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = stringResource(R.string.app_phase),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        actions = {
            IconButton(onClick = onRefresh) {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = stringResource(R.string.action_refresh),
                )
            }
        },
    )
}

@Composable
private fun CemBottomBar(destination: Destination, onSelect: (Destination) -> Unit) {
    NavigationBar {
        Destination.values().forEach { entry ->
            NavigationBarItem(
                selected = destination == entry,
                onClick = { onSelect(entry) },
                icon = {
                    Icon(
                        imageVector = entry.icon(),
                        contentDescription = null,
                    )
                },
                label = { Text(stringResource(entry.labelRes)) },
            )
        }
    }
}
