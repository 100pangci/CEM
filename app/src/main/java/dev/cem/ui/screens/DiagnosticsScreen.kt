package dev.cem.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.cem.manager.HostStatus
import dev.cem.manager.ManagedExtension
import dev.cem.runtime.install.crx.StoreUpdateRunSummary
import dev.cem.ui.ChromeInstallInfo
import dev.cem.probe.R
import dev.cem.ui.components.BulletLine
import dev.cem.ui.components.HostStatusCard
import dev.cem.ui.components.SectionCard
import dev.cem.ui.components.chromeInstallSummary

@Composable
internal fun DiagnosticsScreen(
    host: HostStatus?,
    chrome: ChromeInstallInfo,
    extensions: List<ManagedExtension>,
    repositoryError: String?,
    autoUpdates: Boolean,
    updateResult: StoreUpdateRunSummary?,
    onAutoUpdates: (Boolean) -> Unit,
    exporting: Boolean,
    exportFeedback: String?,
    onExport: () -> Unit,
    backupAvailable: Boolean,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { HostStatusCard(host = host) }
            item {
                SectionCard(title = stringResource(R.string.diagnostics_chrome_section)) {
                    Text(
                        text = chromeInstallSummary(chrome),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        text = stringResource(R.string.chrome_source_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = stringResource(R.string.diagnostics_lsposed_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            item {
                SectionCard(title = stringResource(R.string.diagnostics_runtime_section)) {
                    Text(
                        text = stringResource(
                            R.string.diagnostics_runtime_count,
                            extensions.size,
                            extensions.count { it.enabled },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = if (repositoryError == null) {
                            stringResource(R.string.diagnostics_runtime_error_none)
                        } else {
                            stringResource(R.string.diagnostics_runtime_error, repositoryError)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (repositoryError == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                    )
                }
            }
            item {
                SectionCard(title = stringResource(R.string.store_auto_title)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.store_auto_toggle), modifier = Modifier.weight(1f))
                        Switch(checked = autoUpdates, onCheckedChange = onAutoUpdates)
                    }
                    Text(stringResource(R.string.store_auto_note), style = MaterialTheme.typography.bodySmall)
                    updateResult?.let { result ->
                        Text(stringResource(R.string.store_auto_result, result.checked, result.updated,
                            result.needsApproval, result.failed), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                SectionCard(title = stringResource(R.string.diagnostics_boundaries_section)) {
                    BulletLine(stringResource(R.string.diagnostics_boundary_runtime))
                    BulletLine(stringResource(R.string.diagnostics_boundary_capabilities))
                    BulletLine(stringResource(R.string.diagnostics_boundary_timing))
                    BulletLine(stringResource(R.string.diagnostics_boundary_chrome))
                }
            }
            item {
                SectionCard(title = stringResource(R.string.installation_backup_title)) {
                    Text(
                        stringResource(R.string.installation_backup_warning),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Button(
                        onClick = onBackup,
                        enabled = backupAvailable && extensions.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.installation_backup_export)) }
                    Button(
                        onClick = onRestore,
                        enabled = backupAvailable && extensions.isEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.installation_backup_import)) }
                }
            }
            item {
                SectionCard(title = stringResource(R.string.diagnostics_export_title)) {
                    Text(
                        text = stringResource(R.string.diagnostics_export_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = exportFeedback ?: stringResource(R.string.diagnostics_export_none),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onExport,
                        enabled = !exporting,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (exporting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.diagnostics_exporting))
                        } else {
                            Text(stringResource(R.string.diagnostics_export_action))
                        }
                    }
                }
            }
        }
    }
}
