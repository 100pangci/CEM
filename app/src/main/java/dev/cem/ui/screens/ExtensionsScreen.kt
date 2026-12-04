package dev.cem.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.cem.manager.HostStatus
import dev.cem.manager.ManagedExtension
import dev.cem.probe.R
import dev.cem.runtime.install.InstallSource
import dev.cem.runtime.pages.ExtensionPageKind
import dev.cem.ui.SharedTextDraft
import dev.cem.ui.StoreReference
import dev.cem.ui.components.ExtensionAvatar
import dev.cem.ui.components.SectionCard
import dev.cem.ui.components.TagSection
import dev.cem.ui.installSourceLabel

@Composable
internal fun ExtensionsScreen(
    extensions: List<ManagedExtension>,
    host: HostStatus?,
    busyIds: Set<String>,
    sharedDraft: SharedTextDraft?,
    onSharedDraftHandled: (Long) -> Unit,
    onInstallZip: () -> Unit,
    onImportDirectory: () -> Unit,
    onPrepareStore: (String, String?) -> Unit,
    onToggle: (ManagedExtension, Boolean) -> Unit,
    onUpdate: (ManagedExtension) -> Unit,
    onPermissions: (ManagedExtension, Set<String>) -> Unit,
    onOpenPage: (ManagedExtension, ExtensionPageKind) -> Unit,
    onUninstall: (ManagedExtension) -> Unit,
) {
    var permissionTarget by remember { mutableStateOf<ManagedExtension?>(null) }
    var pageOpenTarget by remember { mutableStateOf<Pair<ManagedExtension, ExtensionPageKind>?>(null) }
    var uninstallTarget by remember { mutableStateOf<ManagedExtension?>(null) }

    var storeDialogOpen by rememberSaveable { mutableStateOf(false) }
    var storeReferenceText by rememberSaveable { mutableStateOf("") }
    var storeUpdateId by rememberSaveable { mutableStateOf<String?>(null) }
    var storeUpdateName by rememberSaveable { mutableStateOf<String?>(null) }
    var storeFromShare by rememberSaveable { mutableStateOf(false) }
    var storeReferenceInvalid by rememberSaveable { mutableStateOf(false) }

    fun openStoreDialog(
        reference: String,
        updateId: String?,
        updateName: String?,
        fromShare: Boolean,
    ) {
        storeReferenceText = reference
        storeUpdateId = updateId
        storeUpdateName = updateName
        storeFromShare = fromShare
        storeReferenceInvalid = false
        storeDialogOpen = true
    }

    // Share text is only a draft: opening the dialog performs no network I/O.
    LaunchedEffect(sharedDraft?.id) {
        val draft = sharedDraft ?: return@LaunchedEffect
        openStoreDialog(
            reference = StoreReference.draftFromSharedText(draft.text),
            updateId = null,
            updateName = null,
            fromShare = true,
        )
        onSharedDraftHandled(draft.id)
    }

    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                InstallHeader(
                    extensionCount = extensions.size,
                    enabledCount = extensions.count { it.enabled },
                    onInstallStore = { openStoreDialog("", null, null, false) },
                    onInstallZip = onInstallZip,
                    onImportDirectory = onImportDirectory,
                )
            }
            if (extensions.isEmpty()) {
                item {
                    EmptyState(
                        onInstallStore = { openStoreDialog("", null, null, false) },
                        onInstallZip = onInstallZip,
                        onImportDirectory = onImportDirectory,
                    )
                }
            } else {
                items(items = extensions, key = { it.id }) { extension ->
                    ExtensionCard(
                        extension = extension,
                        host = host,
                        busy = extension.id in busyIds,
                        onToggle = { enabled -> onToggle(extension, enabled) },
                        onUpdate = {
                            if (extension.source == InstallSource.CHROME_WEB_STORE) {
                                openStoreDialog(
                                    reference = extension.id,
                                    updateId = extension.id,
                                    updateName = extension.name,
                                    fromShare = false,
                                )
                            } else {
                                onUpdate(extension)
                            }
                        },
                        onPermissions = { permissionTarget = extension },
                        onOpenPage = { kind -> pageOpenTarget = extension to kind },
                        onUninstall = { uninstallTarget = extension },
                    )
                }
            }
        }
    }

    permissionTarget?.let { extension ->
        val choices = extension.executablePermissions.sorted()
        var selected by remember(extension.revision) { mutableStateOf(extension.grantedPermissions intersect choices.toSet()) }
        AlertDialog(
            onDismissRequest = { permissionTarget = null },
            title = { Text(stringResource(R.string.extension_manage_permissions, extension.name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.extension_permission_notice))
                    choices.forEach { permission ->
                        val checked = permission in selected
                        Row(
                            modifier = Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                                selected = if (it) selected + permission else selected - permission
                            }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Spacer(Modifier.width(8.dp))
                            Text(permission)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = selected != extension.grantedPermissions,
                    onClick = {
                        permissionTarget = null
                        onPermissions(extension, selected)
                    },
                ) { Text(stringResource(R.string.extension_save_permissions)) }
            },
            dismissButton = {
                TextButton(onClick = { permissionTarget = null }) { Text(stringResource(R.string.dialog_cancel)) }
            },
        )
    }

    pageOpenTarget?.let { (extension, kind) ->
        val pageName = stringResource(when (kind) {
            ExtensionPageKind.POPUP -> R.string.extension_page_popup_name
            ExtensionPageKind.OPTIONS -> R.string.extension_page_options_name
        })
        AlertDialog(
            onDismissRequest = { pageOpenTarget = null },
            title = { Text(stringResource(R.string.dialog_open_page_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.dialog_open_page_body, extension.name, pageName))
                    Text(stringResource(R.string.dialog_open_page_boundary))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pageOpenTarget = null
                        onOpenPage(extension, kind)
                    },
                ) {
                    Text(stringResource(R.string.dialog_open_page_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { pageOpenTarget = null }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            },
        )
    }

    uninstallTarget?.let { extension ->
        AlertDialog(
            onDismissRequest = { uninstallTarget = null },
            title = { Text(stringResource(R.string.dialog_uninstall_title)) },
            text = { Text(stringResource(R.string.dialog_uninstall_body, extension.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        uninstallTarget = null
                        onUninstall(extension)
                    },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                ) {
                    Text(stringResource(R.string.dialog_uninstall_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { uninstallTarget = null }) {
                    Text(stringResource(R.string.dialog_cancel))
                }
            },
        )
    }

    if (storeDialogOpen) {
        StoreInstallDialog(
            reference = storeReferenceText,
            updateId = storeUpdateId,
            updateName = storeUpdateName,
            fromShare = storeFromShare,
            invalid = storeReferenceInvalid,
            onReferenceChange = {
                storeReferenceText = it
                storeReferenceInvalid = false
            },
            onDismiss = { storeDialogOpen = false },
            onConfirm = {
                val parsed = StoreReference.parse(storeReferenceText)
                if (parsed == null) {
                    storeReferenceInvalid = true
                } else {
                    storeDialogOpen = false
                    onPrepareStore(parsed, storeUpdateId)
                }
            },
        )
    }
}

@Composable
private fun StoreInstallDialog(
    reference: String,
    updateId: String?,
    updateName: String?,
    fromShare: Boolean,
    invalid: Boolean,
    onReferenceChange: (String) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val fixedUpdate = updateId != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(
                    if (fixedUpdate) {
                        R.string.store_dialog_title_update
                    } else {
                        R.string.store_dialog_title
                    },
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (updateName != null) {
                    Text(
                        text = stringResource(R.string.store_dialog_update_body, updateName),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (fromShare) {
                    Text(
                        text = stringResource(R.string.store_dialog_share_draft),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
                OutlinedTextField(
                    value = reference,
                    onValueChange = { if (!fixedUpdate) onReferenceChange(it) },
                    modifier = Modifier.fillMaxWidth(),
                    readOnly = fixedUpdate,
                    label = { Text(stringResource(R.string.store_dialog_reference_label)) },
                    placeholder = {
                        Text(stringResource(R.string.store_dialog_reference_placeholder))
                    },
                    isError = invalid,
                    minLines = 1,
                    maxLines = 3,
                    supportingText = if (invalid) {
                        { Text(stringResource(R.string.store_dialog_invalid)) }
                    } else {
                        null
                    },
                )
                Text(
                    text = stringResource(R.string.store_dialog_disclosure),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.store_dialog_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.dialog_cancel))
            }
        },
    )
}

@Composable
private fun InstallHeader(
    extensionCount: Int,
    enabledCount: Int,
    onInstallStore: () -> Unit,
    onInstallZip: () -> Unit,
    onImportDirectory: () -> Unit,
) {
    SectionCard {
        Text(
            text = stringResource(R.string.extensions_summary, extensionCount, enabledCount),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = onInstallStore,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.import_store))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onInstallZip,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.import_zip))
            }
            OutlinedButton(
                onClick = onImportDirectory,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.import_directory))
            }
        }
    }
}

@Composable
private fun EmptyState(
    onInstallStore: () -> Unit,
    onInstallZip: () -> Unit,
    onImportDirectory: () -> Unit,
) {
    SectionCard(title = stringResource(R.string.extensions_empty_title)) {
        Text(
            text = stringResource(R.string.extensions_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
            onClick = onInstallStore,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.import_store))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = onInstallZip,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.import_zip))
            }
            OutlinedButton(
                onClick = onImportDirectory,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.import_directory))
            }
        }
    }
}

private enum class ExtensionRuntimeState(val labelRes: Int) {
    DISABLED(R.string.extension_status_disabled),
    WAITING_HOST(R.string.extension_status_waiting_host),
    HOST_CONNECTED_NO_PRODUCTION(R.string.extension_status_no_production),
}

private fun extensionRuntimeState(
    extension: ManagedExtension,
    host: HostStatus?,
): ExtensionRuntimeState = when {
    !extension.enabled -> ExtensionRuntimeState.DISABLED
    host == null -> ExtensionRuntimeState.WAITING_HOST
    else -> ExtensionRuntimeState.HOST_CONNECTED_NO_PRODUCTION
}

@Composable
private fun RuntimeStatusPill(state: ExtensionRuntimeState) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Text(
            text = stringResource(state.labelRes),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ExtensionCard(
    extension: ManagedExtension,
    host: HostStatus?,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onUpdate: () -> Unit,
    onPermissions: () -> Unit,
    onOpenPage: (ExtensionPageKind) -> Unit,
    onUninstall: () -> Unit,
) {
    var expanded by rememberSaveable(extension.id) { mutableStateOf(false) }
    val storageGranted = "storage" in extension.grantedPermissions
    val storageRequested = "storage" in extension.requestedPermissions
    val runtimeState = extensionRuntimeState(extension, host)
    val storeSource = extension.source == InstallSource.CHROME_WEB_STORE
    val sourceLabel = installSourceLabel(extension.source)

    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ExtensionAvatar(icon = extension.icon, name = extension.name)
            Spacer(Modifier.width(12.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = extension.name,
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = stringResource(
                        R.string.extension_manifest_version,
                        extension.manifestVersion,
                    ) + " · " + extension.version,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = stringResource(
                        R.string.extension_source,
                        sourceLabel,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                RuntimeStatusPill(runtimeState)
            }
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(22.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Row(
                    modifier = Modifier.toggleable(
                        value = extension.enabled,
                        role = Role.Switch,
                        onValueChange = onToggle,
                    ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.extension_enabled),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(end = 4.dp),
                    )
                    Switch(
                        checked = extension.enabled,
                        onCheckedChange = null,
                    )
                }
            }
        }

        Text(
            text = stringResource(R.string.extension_id, extension.id),
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            TextButton(
                onClick = { expanded = !expanded },
                enabled = !busy,
            ) {
                Text(
                    stringResource(
                        if (expanded) R.string.extension_hide_details else R.string.extension_details,
                    ),
                )
            }
            TextButton(onClick = onUpdate, enabled = !busy) {
                Text(
                    stringResource(
                        if (storeSource) {
                            R.string.extension_update_store
                        } else {
                            R.string.extension_update
                        },
                    ),
                )
            }
            if (extension.executablePermissions.isNotEmpty()) {
                TextButton(onClick = onPermissions, enabled = !busy) {
                    Text(stringResource(R.string.extension_configure_permissions))
                }
            }
            if (extension.enabled) {
                for (kind in extension.pageKinds.sortedBy { it.ordinal }) {
                    TextButton(onClick = { onOpenPage(kind) }, enabled = !busy) {
                        Text(stringResource(when (kind) {
                            ExtensionPageKind.POPUP -> R.string.extension_open_popup
                            ExtensionPageKind.OPTIONS -> R.string.extension_open_options
                        }))
                    }
                }
            }
            TextButton(
                onClick = onUninstall,
                enabled = !busy,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(stringResource(R.string.extension_uninstall))
            }
        }

        if (expanded) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.extension_status_title),
                    style = MaterialTheme.typography.bodyMedium,
                )
                RuntimeStatusPill(runtimeState)
            }
            Text(
                text = stringResource(R.string.extension_status_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (storeSource) {
                Text(
                    text = stringResource(R.string.extension_store_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TagSection(
                title = stringResource(R.string.extension_permissions_requested),
                values = extension.requestedPermissions.sorted(),
                emptyText = stringResource(R.string.extension_permissions_none),
            )
            if (extension.unavailablePermissions.isNotEmpty()) TagSection(
                title = stringResource(R.string.extension_permissions_unavailable),
                values = extension.unavailablePermissions,
                emptyText = "",
            )
            if (extension.declaredPageKinds.isNotEmpty()) {
                Text(
                    text = stringResource(R.string.extension_pages_heading),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(R.string.extension_pages_capabilities_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                for (kind in extension.declaredPageKinds.sortedBy { it.ordinal }) {
                    if (kind in extension.pageKinds) continue
                    val pageName = stringResource(when (kind) {
                        ExtensionPageKind.POPUP -> R.string.extension_page_popup_name
                        ExtensionPageKind.OPTIONS -> R.string.extension_page_options_name
                    })
                    Text(
                        text = stringResource(
                            if (extension.enabled) {
                                R.string.extension_page_host_unavailable
                            } else {
                                R.string.extension_page_extension_disabled
                            },
                            pageName,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (extension.optionalPermissions.isNotEmpty()) TagSection(
                title = stringResource(R.string.extension_permissions_optional),
                values = extension.optionalPermissions,
                emptyText = "",
            )
            if (extension.declaredHosts.isNotEmpty()) TagSection(
                title = stringResource(R.string.extension_declared_hosts), values = extension.declaredHosts, emptyText = "",
            )
            if (extension.compatibilityGaps.isNotEmpty()) TagSection(
                title = stringResource(R.string.extension_compatibility_gaps), values = extension.compatibilityGaps, emptyText = "",
            )
            TagSection(
                title = stringResource(R.string.extension_permissions_granted),
                values = extension.grantedPermissions.sorted(),
                emptyText = stringResource(R.string.extension_permissions_none),
            )
            TagSection(
                title = stringResource(R.string.extension_matches),
                values = extension.matches,
                emptyText = stringResource(R.string.not_available),
            )
            TagSection(
                title = stringResource(R.string.extension_exclude_matches),
                values = extension.excludeMatches,
                emptyText = stringResource(R.string.not_available),
            )
            Text(
                text = stringResource(R.string.import_matches_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TagSection(
                title = stringResource(R.string.extension_timings),
                values = extension.timings,
                emptyText = stringResource(R.string.not_available),
            )
            if (storageRequested || storageGranted) {
                Text(
                    text = stringResource(
                        if (storageGranted) {
                            R.string.extension_storage_note
                        } else {
                            R.string.extension_no_storage_grant
                        },
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
