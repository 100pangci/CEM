package dev.cem.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.cem.ui.theme.CemTheme
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Single exported UI entry point.
 *
 * `dev.cem.action.INSTALL` only opens the system document picker for the user.
 * `dev.cem.action.MANAGE` only selects the extension-management tab.
 * No URI, extra, token or operation is accepted from the launching intent; args
 * are deliberately ignored. Regular launcher intents stay on the home tab and
 * do not auto-open a picker.
 *
 * MANAGE is intentionally not an intent-filter action: only an explicit
 * component intent can reach it.
 */
class MainActivity : ComponentActivity() {
    private val installRequests = MutableStateFlow(0L)
    private val manageRequests = MutableStateFlow(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            when (intent?.action) {
                ACTION_INSTALL -> installRequests.value += 1L
                ACTION_MANAGE -> manageRequests.value += 1L
            }
        }
        val startInExtensions = savedInstanceState == null && intent?.action == ACTION_MANAGE
        setContent {
            CemTheme {
                CemApp(
                    installRequests = installRequests,
                    manageRequests = manageRequests,
                    startInExtensions = startInExtensions,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        when (intent.action) {
            ACTION_INSTALL -> installRequests.value += 1L
            ACTION_MANAGE -> manageRequests.value += 1L
        }
    }

    companion object {
        const val ACTION_INSTALL = "dev.cem.action.INSTALL"
        const val ACTION_MANAGE = "dev.cem.action.MANAGE"
    }
}
