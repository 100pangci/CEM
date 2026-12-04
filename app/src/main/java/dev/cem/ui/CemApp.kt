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
import dev.cem.runtime.pages.android.ExtensionPageActivity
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

/**
 * ZIP and CRX provider MIME types. Chrome does not register a single stable
 * `.crx` type on Android, so both standard archive types and the extension
 * type are offered; the manager decides by file magic and rejects anything
 * that is neither a ZIP nor a signed CRX.
 */
private val LOCAL_PACKAGE_MIME_TYPES = arrayOf(
    "application/zip",
    "application/x-zip-compressed",
    "application/x-chrome-extension",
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
    sharedDrafts: StateFlow<SharedTextDraft?>,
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
    val autoUpdates by viewModel.autoUpdates.collectAsStateWithLifecycle()
    val updateResult by viewModel.updateResult.collectAsStateWithLifecycle()
    val exporting by viewModel.exporting.collectAsStateWithLifecycle()
    val exportFeedback by viewModel.exportFeedback.collectAsStateWithLifecycle()
    val installRequestCount by installRequests.collectAsStateWithLifecycle()
    val manageRequestCount by manageRequests.collectAsStateWithLifecycle()
    val sharedDraft by sharedDrafts.collectAsStateWithLifecycle()

    // Expected "nothing newer" outcomes are surfaced as an up-to-date message,
    // not as a repository error banner on the management screen.
    val visibleRepositoryError = repositoryError?.takeUnless { isStoreUpToDateCode(it) }

    var destination by rememberSaveable {
        mutableStateOf(if (startInExtensions) Destination.EXTENSIONS else Destination.HOME)
    }
    var pendingUpdateId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingStoreDraft by remember { mutableStateOf<SharedTextDraft?>(null) }
    var importPickerOpen by remember { mutableStateOf(false) }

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

    val backupPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        if (uri != null) viewModel.backupInstallations(uri)
    }
    val restorePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) viewModel.restoreInstallations(uri)
    }

    fun openZipPicker(updateId: String?) {
        if (viewModel.isImportBusy() || importPickerOpen) {
            viewModel.notifyImportBusy()
            return
        }
        pendingUpdateId = updateId
        importPickerOpen = true
        zipPicker.launch(LOCAL_PACKAGE_MIME_TYPES)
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

    // A share only supplies a draft for the store dialog. Nothing here starts a
    // network request; the user must confirm inside the dialog first.
    LaunchedEffect(sharedDraft?.id) {
        val draft = sharedDraft ?: return@LaunchedEffect
        pendingStoreDraft = draft
        destination = Destination.EXTENSIONS
    }

    LaunchedEffect(viewModel, snackbarHostState) {
        viewModel.events.collect { event ->
            when (event) {
                is UiEvent.Message -> scope.launch {
                    snackbarHostState.showSnackbar(event.text)
                }
                UiEvent.ShowExtensions -> destination = Destination.EXTENSIONS
                is UiEvent.OpenExtensionPage -> context.startActivity(ExtensionPageActivity.createIntent(context, event.token))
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
                    if (visibleRepositoryError != null) {
                        RepositoryErrorBanner(
                            text = visibleRepositoryError,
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
                                sharedDraft = pendingStoreDraft,
                                onSharedDraftHandled = { draftId ->
                                    if (pendingStoreDraft?.id == draftId) {
                                        pendingStoreDraft = null
                                    }
                                },
                                onInstallZip = { openZipPicker(null) },
                                onImportDirectory = { openDirectoryPicker() },
                                onPrepareStore = { reference, updateId ->
                                    viewModel.prepareStore(reference, updateId)
                                },
                                onToggle = viewModel::setEnabled,
                                onUpdate = { extension -> openZipPicker(extension.id) },
                                onPermissions = viewModel::updatePermissions,
                                onOpenPage = viewModel::openPage,
                                onUninstall = viewModel::uninstall,
                            )
                            Destination.DIAGNOSTICS -> DiagnosticsScreen(
                                host = host,
                                chrome = chrome,
                                extensions = extensions,
                                repositoryError = visibleRepositoryError,
                                autoUpdates = autoUpdates,
                                updateResult = updateResult,
                                onAutoUpdates = viewModel::setAutoUpdates,
                                exporting = exporting,
                                exportFeedback = exportFeedback,
                                backupAvailable = INSTALLATION_BACKUP_ACTION !in busyIds && !importPickerOpen,
                                onBackup = { backupPicker.launch("cem-installations.cembak") },
                                onRestore = { restorePicker.launch(arrayOf("application/octet-stream")) },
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
                repositoryError = visibleRepositoryError,
                onToggleGrant = viewModel::toggleGrant,
                onSelectAll = viewModel::selectAllGrants,
                onConfirm = viewModel::confirmImport,
                onCancel = viewModel::cancelImport,
                onRetry = { failed ->
                    val reference = failed.storeReference
                    if (reference != null) {
                        viewModel.prepareStore(reference, failed.updateId)
                    } else if (failed.isDirectory) {
                        openDirectoryPicker()
                    } else {
                        openZipPicker(failed.updateId)
                    }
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
