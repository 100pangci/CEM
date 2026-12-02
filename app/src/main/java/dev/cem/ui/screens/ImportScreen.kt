package dev.cem.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.cem.manager.ImportPreview
import dev.cem.probe.R
import dev.cem.ui.ImportUiState
import dev.cem.ui.components.ExtensionAvatar
import dev.cem.ui.components.RepositoryErrorBanner
import dev.cem.ui.components.SectionCard
import dev.cem.ui.components.StatusPill
import dev.cem.ui.components.TagSection
import dev.cem.ui.installSourceLabel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImportScreen(
    state: ImportUiState,
    repositoryError: String?,
    onToggleGrant: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onRetry: (ImportUiState.Failed) -> Unit,
) {
    val submitting = state is ImportUiState.Submitting
    val updateId = state.updateId()
    val isUpdate = updateId != null

    BackHandler(enabled = state !is ImportUiState.Idle) {
        if (!submitting) onCancel()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (isUpdate) R.string.import_title_update else R.string.import_title_install,
                        ),
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onCancel, enabled = !submitting) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                        )
                    }
                },
            )
        },
        bottomBar = {
            if (state is ImportUiState.Ready || state is ImportUiState.Submitting) {
                ImportActions(
                    isUpdate = isUpdate,
                    submitting = submitting,
                    onConfirm = onConfirm,
                    onCancel = onCancel,
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            if (repositoryError != null) {
                RepositoryErrorBanner(
                    text = repositoryError,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            when (state) {
                ImportUiState.Idle -> Box(Modifier.fillMaxSize())
                is ImportUiState.Preparing -> PreparingContent(state, onCancel)
                is ImportUiState.Ready -> PreviewBody(
                    preview = state.preview,
                    selectedGrants = state.selectedGrants,
                    interactive = true,
                    isUpdate = state.isUpdate,
                    isStore = state.storeReference != null,
                    preserveExisting = state.storeReference != null && state.isUpdate,
                    onToggleGrant = onToggleGrant,
                    onSelectAll = onSelectAll,
                )
                is ImportUiState.Submitting -> PreviewBody(
                    preview = state.preview,
                    selectedGrants = state.selectedGrants,
                    interactive = false,
                    isUpdate = state.isUpdate,
                    isStore = state.storeReference != null,
                    preserveExisting = state.storeReference != null && state.isUpdate,
                    onToggleGrant = onToggleGrant,
                    onSelectAll = onSelectAll,
                )
                is ImportUiState.Failed -> FailedContent(state, onCancel, onRetry)
            }
        }
    }
}

private fun ImportUiState.updateId(): String? = when (this) {
    ImportUiState.Idle -> null
    is ImportUiState.Preparing -> updateId
    is ImportUiState.Ready -> preview.updateId
    is ImportUiState.Submitting -> preview.updateId
    is ImportUiState.Failed -> updateId
}

@Composable
private fun PreparingContent(state: ImportUiState.Preparing, onCancel: () -> Unit) {
    val fromStore = state.storeReference != null
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Spacer(Modifier.size(20.dp))
        Text(
            text = stringResource(
                if (fromStore) R.string.import_preparing_store else R.string.import_preparing,
            ),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(8.dp))
        Text(
            text = stringResource(
                when {
                    fromStore -> R.string.import_preparing_store_detail
                    state.isDirectory -> R.string.import_preparing_directory
                    else -> R.string.import_preparing_zip
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.size(24.dp))
        OutlinedButton(onClick = onCancel) {
            Text(stringResource(R.string.import_cancel))
        }
    }
}

@Composable
private fun FailedContent(
    state: ImportUiState.Failed,
    onCancel: () -> Unit,
    onRetry: (ImportUiState.Failed) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard(title = stringResource(R.string.import_failed_title)) {
            Text(
                text = stringResource(R.string.import_failed_body, state.code),
                style = MaterialTheme.typography.bodyLarge,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.error,
            )
            Text(
                text = stringResource(R.string.import_failed_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onRetry(state) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        stringResource(
                            if (state.storeReference != null) {
                                R.string.import_retry_store
                            } else {
                                R.string.import_retry
                            },
                        ),
                    )
                }
                OutlinedButton(
                    onClick = onCancel,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.import_close))
                }
            }
        }
    }
}

@Composable
private fun PreviewBody(
    preview: ImportPreview,
    selectedGrants: Set<String>,
    interactive: Boolean,
    isUpdate: Boolean,
    isStore: Boolean,
    preserveExisting: Boolean,
    onToggleGrant: (String) -> Unit,
    onSelectAll: (Boolean) -> Unit,
) {
    val sourceLabel = installSourceLabel(preview.source)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ExtensionAvatar(
                    icon = preview.icon,
                    name = preview.name,
                    size = 64.dp,
                )
                Spacer(Modifier.width(16.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = preview.name,
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    Text(
                        text = "${preview.version} · " + stringResource(
                            R.string.extension_manifest_version,
                            preview.manifestVersion,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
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
                    if (isUpdate) {
                        StatusPill(
                            text = stringResource(R.string.import_update_badge),
                            positive = true,
                        )
                    }
                }
            }
            if (preview.extensionId != null) {
                Text(
                    text = stringResource(R.string.extension_id, preview.extensionId),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (preview.updateId != null) {
                Text(
                    text = stringResource(R.string.import_update_target, preview.updateId),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        preview.description?.takeIf(String::isNotBlank)?.let {
            SectionCard(title = stringResource(R.string.extension_description)) {
                Text(it, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
        }

        SectionCard(title = stringResource(R.string.import_permissions_title)) {
            val requested = preview.requestedPermissions.sorted()
            if (requested.isEmpty()) {
                Text(
                    text = stringResource(R.string.import_permissions_none),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(
                        onClick = { onSelectAll(true) },
                        enabled = interactive,
                    ) {
                        Text(stringResource(R.string.import_select_all))
                    }
                    TextButton(
                        onClick = { onSelectAll(false) },
                        enabled = interactive,
                    ) {
                        Text(stringResource(R.string.import_select_none))
                    }
                }
                requested.forEach { permission ->
                    val checked = permission in selectedGrants
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                enabled = interactive,
                                role = Role.Checkbox,
                                onValueChange = { onToggleGrant(permission) },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = null,
                            enabled = interactive,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = permission,
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
            Text(
                text = stringResource(R.string.import_permissions_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (preserveExisting) {
                Text(
                    text = stringResource(R.string.import_store_preserved_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (isUpdate && preview.existingGrants.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.import_existing_grants,
                        preview.existingGrants.sorted().joinToString(", "),
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
        }

        SectionCard {
            if (preview.unavailablePermissions.isNotEmpty()) TagSection(
                title = stringResource(R.string.import_not_grantable_permissions),
                values = preview.unavailablePermissions, emptyText = "",
            )
            if (preview.optionalPermissions.isNotEmpty()) TagSection(
                title = stringResource(R.string.import_optional_permissions_readonly),
                values = preview.optionalPermissions, emptyText = "",
            )
            if (preview.declaredHosts.isNotEmpty()) TagSection(
                title = stringResource(R.string.extension_declared_hosts), values = preview.declaredHosts, emptyText = "",
            )
            if (preview.compatibilityGaps.isNotEmpty()) TagSection(
                title = stringResource(R.string.extension_compatibility_gaps), values = preview.compatibilityGaps, emptyText = "",
            )
            TagSection(
                title = stringResource(R.string.import_matches_title),
                values = preview.matches,
                emptyText = stringResource(R.string.not_available),
            )
            TagSection(
                title = stringResource(R.string.import_excludes_title),
                values = preview.excludeMatches,
                emptyText = stringResource(R.string.not_available),
            )
            TagSection(
                title = stringResource(R.string.import_timings_title),
                values = preview.timings,
                emptyText = stringResource(R.string.not_available),
            )
            Text(
                text = stringResource(R.string.import_matches_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard {
            Text(
                text = stringResource(
                    if (isUpdate) R.string.import_update_note else R.string.import_install_note,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (isStore) {
                Text(
                    text = stringResource(R.string.import_store_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ImportActions(
    isUpdate: Boolean,
    submitting: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(tonalElevation = 3.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = onCancel,
                enabled = !submitting,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.dialog_cancel))
            }
            Button(
                onClick = onConfirm,
                enabled = !submitting,
                modifier = Modifier.weight(1f),
            ) {
                if (submitting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.import_submitting))
                } else {
                    Text(
                        stringResource(
                            if (isUpdate) {
                                R.string.import_confirm_update
                            } else {
                                R.string.import_confirm_install
                            },
                        ),
                    )
                }
            }
        }
    }
}
