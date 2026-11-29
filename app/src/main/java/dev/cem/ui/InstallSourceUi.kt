package dev.cem.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.cem.probe.R
import dev.cem.runtime.install.InstallSource

@Composable
internal fun installSourceLabel(source: InstallSource): String = stringResource(
    when (source) {
        InstallSource.ZIP -> R.string.source_zip
        InstallSource.UNPACKED -> R.string.source_unpacked
        InstallSource.SIGNED_CRX -> R.string.source_signed_crx
        InstallSource.CHROME_WEB_STORE -> R.string.source_chrome_web_store
    },
)
