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
 * `ACTION_SEND` with `text/plain` is accepted as a draft for the Chrome Web
 * Store dialog; the text is not fetched and no network request starts until the
 * user explicitly confirms the dialog.
 * No URI, extra, token or operation other than that share text is accepted from
 * the launching intent. Regular launcher intents stay on the home tab and do
 * not auto-open a picker.
 *
 * MANAGE is intentionally not an intent-filter action: only an explicit
 * component intent can reach it.
 */
class MainActivity : ComponentActivity() {
    private val installRequests = MutableStateFlow(0L)
    private val manageRequests = MutableStateFlow(0L)
    private val sharedDrafts = MutableStateFlow<SharedTextDraft?>(null)
    private var shareSequence = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            when (intent?.action) {
                ACTION_INSTALL -> installRequests.value += 1L
                ACTION_MANAGE -> manageRequests.value += 1L
                Intent.ACTION_SEND -> acceptSharedText(intent)
            }
        }
        val startInExtensions = savedInstanceState == null &&
            (intent?.action == ACTION_MANAGE || intent?.action == Intent.ACTION_SEND)
        setContent {
            CemTheme {
                CemApp(
                    installRequests = installRequests,
                    manageRequests = manageRequests,
                    sharedDrafts = sharedDrafts,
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
            Intent.ACTION_SEND -> acceptSharedText(intent)
        }
    }

    /** Keeps only bounded `text/plain` text as a dialog draft; never fetches it. */
    private fun acceptSharedText(intent: Intent) {
        val mime = intent.type?.substringBefore(';')?.trim()
        if (!mime.equals("text/plain", ignoreCase = true)) return
        val text = runCatching {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        }.getOrNull()
            ?.trim()
            ?.take(MAX_SHARED_TEXT_CHARS)
            .orEmpty()
        if (text.isEmpty()) return
        sharedDrafts.value = SharedTextDraft(++shareSequence, text)
    }

    companion object {
        const val ACTION_INSTALL = "dev.cem.action.INSTALL"
        const val ACTION_MANAGE = "dev.cem.action.MANAGE"
        private const val MAX_SHARED_TEXT_CHARS = 1024
    }
}
