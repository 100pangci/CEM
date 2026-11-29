package dev.cem.ui

import android.app.Application
import android.net.Uri
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.cem.manager.HostStatus
import dev.cem.manager.ManagedExtension
import dev.cem.manager.ManagerRepository
import dev.cem.manager.managerErrorCode
import dev.cem.probe.BuildConfig
import dev.cem.probe.R
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * UI-facing state over [ManagerRepository]. Installation, consent and host
 * reporting stay in the manager layer; this class only sequences UI actions and
 * formats results. Failures are surfaced with [managerErrorCode], never as
 * fabricated success.
 */
internal class CemViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val repository = ManagerRepository.get(application)

    val extensions: StateFlow<List<ManagedExtension>> = repository.extensions
    val host: StateFlow<HostStatus?> = repository.host
    val error: StateFlow<String?> = repository.error

    private val mutableImport = MutableStateFlow<ImportUiState>(ImportUiState.Idle)
    val importState: StateFlow<ImportUiState> = mutableImport.asStateFlow()

    private val mutableBusyIds = MutableStateFlow<Set<String>>(emptySet())
    val busyIds: StateFlow<Set<String>> = mutableBusyIds.asStateFlow()

    private val mutableChrome = MutableStateFlow(queryChromeInstall(application.packageManager))
    val chrome: StateFlow<ChromeInstallInfo> = mutableChrome.asStateFlow()

    private val mutableExporting = MutableStateFlow(false)
    val exporting: StateFlow<Boolean> = mutableExporting.asStateFlow()

    private val mutableExportFeedback = MutableStateFlow<String?>(null)
    val exportFeedback: StateFlow<String?> = mutableExportFeedback.asStateFlow()

    private val mutableEvents = MutableSharedFlow<UiEvent>(extraBufferCapacity = 16)
    val events = mutableEvents.asSharedFlow()

    private var prepareSerial = 0L
    private var prepareActive = false

    init {
        refreshAll()
    }

    fun refreshAll() {
        mutableChrome.value = queryChromeInstall(app.packageManager)
        viewModelScope.launch {
            try {
                repository.refresh()
            } catch (exception: CancellationException) {
                throw exception
            } catch (_: Exception) {
                // The repository publishes the error code on its error flow.
            }
        }
    }

    fun isImportBusy(): Boolean = prepareActive || when (mutableImport.value) {
        ImportUiState.Idle, is ImportUiState.Failed -> false
        else -> true
    }

    fun notifyImportBusy() {
        mutableEvents.tryEmit(UiEvent.Message(app.getString(R.string.import_busy_toast)))
    }

    fun prepare(uri: Uri, isDirectory: Boolean, updateId: String?) {
        if (isImportBusy()) {
            notifyImportBusy()
            return
        }
        val serial = ++prepareSerial
        prepareActive = true
        mutableImport.value = ImportUiState.Preparing(serial, isDirectory, updateId)
        viewModelScope.launch {
            try {
                val preview = repository.prepare(uri, isDirectory, updateId)
                val current = mutableImport.value
                if (current is ImportUiState.Preparing && current.serial == serial) {
                    mutableImport.value = ImportUiState.Ready(
                        preview = preview,
                        selectedGrants = emptySet(),
                        isDirectory = isDirectory,
                    )
                } else {
                    runCatching { repository.cancel(preview.token) }
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val current = mutableImport.value
                if (current is ImportUiState.Preparing && current.serial == serial) {
                    mutableImport.value = ImportUiState.Failed(
                        code = managerErrorCode(exception),
                        isDirectory = isDirectory,
                        updateId = updateId,
                    )
                }
            } finally {
                prepareActive = false
            }
        }
    }

    fun toggleGrant(permission: String) {
        val current = mutableImport.value as? ImportUiState.Ready ?: return
        val selected = if (permission in current.selectedGrants) {
            current.selectedGrants - permission
        } else {
            current.selectedGrants + permission
        }
        mutableImport.value = current.copy(selectedGrants = selected)
    }

    fun selectAllGrants(selected: Boolean) {
        val current = mutableImport.value as? ImportUiState.Ready ?: return
        mutableImport.value = current.copy(
            selectedGrants = if (selected) current.preview.requestedPermissions else emptySet(),
        )
    }

    fun confirmImport() {
        val current = mutableImport.value as? ImportUiState.Ready ?: return
        mutableImport.value = ImportUiState.Submitting(
            preview = current.preview,
            selectedGrants = current.selectedGrants,
            isDirectory = current.isDirectory,
        )
        viewModelScope.launch {
            try {
                repository.confirm(current.preview.token, current.selectedGrants)
                val message = if (current.isUpdate) {
                    app.getString(R.string.import_success_updated, current.preview.name)
                } else {
                    app.getString(R.string.import_success_installed, current.preview.name)
                }
                mutableImport.value = ImportUiState.Idle
                mutableEvents.emit(UiEvent.ShowExtensions)
                mutableEvents.emit(UiEvent.Message(message))
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                mutableImport.value = ImportUiState.Failed(
                    code = managerErrorCode(exception),
                    isDirectory = current.isDirectory,
                    updateId = current.preview.updateId,
                )
            }
        }
    }

    fun cancelImport() {
        val current = mutableImport.value
        when (current) {
            ImportUiState.Idle, is ImportUiState.Submitting -> Unit
            is ImportUiState.Preparing -> {
                prepareSerial++
                mutableImport.value = ImportUiState.Idle
            }
            is ImportUiState.Ready -> {
                prepareSerial++
                mutableImport.value = ImportUiState.Idle
                viewModelScope.launch {
                    runCatching { repository.cancel(current.preview.token) }
                }
            }
            is ImportUiState.Failed -> {
                mutableImport.value = ImportUiState.Idle
            }
        }
    }

    fun setEnabled(extension: ManagedExtension, enabled: Boolean) {
        launchAction(extension.id) {
            repository.setEnabled(extension.id, enabled, extension.revision)
            null
        }
    }

    fun uninstall(extension: ManagedExtension) {
        launchAction(extension.id) {
            repository.uninstall(extension.id, extension.revision)
            app.getString(R.string.extension_uninstalled_toast, extension.name)
        }
    }

    fun revokeStorage(extension: ManagedExtension) {
        launchAction(extension.id) {
            repository.revokeStorage(extension.id, extension.revision)
            app.getString(R.string.extension_revoked_toast, extension.name)
        }
    }

    fun exportDiagnostics(uri: Uri) {
        if (mutableExporting.value) return
        mutableExporting.value = true
        viewModelScope.launch {
            try {
                mutableChrome.value = queryChromeInstall(app.packageManager)
                val document = DiagnosticsReport.render(snapshot())
                val bytes = document.toByteArray(Charsets.UTF_8)
                val written = withContext(Dispatchers.IO) {
                    val output = app.contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("cannot open diagnostics output")
                    output.use { it.write(bytes) }
                    bytes.size
                }
                val feedback = app.getString(R.string.diagnostics_export_success, written)
                mutableExportFeedback.value = feedback
                mutableEvents.emit(UiEvent.Message(feedback))
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                val feedback = app.getString(
                    R.string.diagnostics_export_failed,
                    managerErrorCode(exception),
                )
                mutableExportFeedback.value = feedback
                mutableEvents.emit(UiEvent.Message(feedback))
            } finally {
                mutableExporting.value = false
            }
        }
    }

    private fun launchAction(id: String, action: suspend () -> String?) {
        viewModelScope.launch {
            mutableBusyIds.update { it + id }
            try {
                action()?.let { mutableEvents.emit(UiEvent.Message(it)) }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                mutableEvents.emit(
                    UiEvent.Message(
                        app.getString(R.string.error_operation_failed, managerErrorCode(exception)),
                    ),
                )
            } finally {
                mutableBusyIds.update { it - id }
            }
        }
    }

    private fun snapshot(): DiagnosticsSnapshot {
        val currentHost = host.value
        return DiagnosticsSnapshot(
            generatedAt = Instant.now().toString(),
            appPackage = BuildConfig.APPLICATION_ID,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            debugBuild = BuildConfig.DEBUG,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            host = currentHost?.let {
                DiagnosticHost(
                    apiVersion = it.apiVersion,
                    chromeVersion = it.chromeVersion,
                    chromeVersionCode = it.chromeVersionCode,
                    split = it.split,
                    adapter = it.adapter,
                    menu = it.menu,
                    lastError = it.lastError,
                )
            },
            chrome = mutableChrome.value,
            extensions = extensions.value.map {
                DiagnosticExtensionSummary(
                    manifestVersion = it.manifestVersion,
                    enabled = it.enabled,
                    requestedPermissions = it.requestedPermissions,
                    grantedPermissions = it.grantedPermissions,
                )
            },
            lastError = error.value,
        )
    }
}
