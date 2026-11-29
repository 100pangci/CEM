package dev.cem.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.cem.manager.HostStatus
import dev.cem.manager.ManagedExtension
import dev.cem.ui.ChromeInstallInfo
import dev.cem.probe.R
import dev.cem.ui.components.ChromeInstallCard
import dev.cem.ui.components.HostStatusCard
import dev.cem.ui.components.SectionCard

@Composable
internal fun HomeScreen(
    host: HostStatus?,
    chrome: ChromeInstallInfo,
    extensions: List<ManagedExtension>,
    onInstallZip: () -> Unit,
    onImportDirectory: () -> Unit,
    onManageExtensions: () -> Unit,
    onDiagnostics: () -> Unit,
) {
    val enabled = extensions.count { it.enabled }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { IntroCard() }
            item { HostStatusCard(host = host, compact = true) }
            item { ChromeInstallCard(chrome) }
            item {
                InstallActionsCard(
                    onInstallZip = onInstallZip,
                    onImportDirectory = onImportDirectory,
                )
            }
            item {
                NavigationCard(
                    title = stringResource(R.string.extensions_title),
                    body = stringResource(
                        R.string.extensions_summary,
                        extensions.size,
                        enabled,
                    ),
                    onClick = onManageExtensions,
                )
            }
            item {
                NavigationCard(
                    title = stringResource(R.string.diagnostics_title),
                    body = stringResource(R.string.open_diagnostics),
                    onClick = onDiagnostics,
                )
            }
            item { LimitsCard() }
        }
    }
}

@Composable
private fun IntroCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_extension),
                contentDescription = null,
                modifier = Modifier.size(44.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.home_heading),
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = stringResource(R.string.home_intro),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(R.string.phase_disclaimer),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
}

@Composable
private fun InstallActionsCard(
    onInstallZip: () -> Unit,
    onImportDirectory: () -> Unit,
) {
    SectionCard(title = stringResource(R.string.extensions_title)) {
        Button(
            onClick = onInstallZip,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.import_zip))
        }
        OutlinedButton(
            onClick = onImportDirectory,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.import_directory))
        }
    }
}

@Composable
private fun NavigationCard(
    title: String,
    body: String,
    onClick: () -> Unit,
) {
    Card(modifier = Modifier
        .fillMaxWidth()
        .clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(text = "›", style = MaterialTheme.typography.headlineSmall)
        }
    }
}

@Composable
private fun LimitsCard() {
    SectionCard(title = stringResource(R.string.limits_title)) {
        Text(
            text = stringResource(R.string.limits_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
