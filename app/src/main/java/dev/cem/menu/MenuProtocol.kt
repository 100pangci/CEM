package dev.cem.menu

/**
 * Menu lifecycle reported to the management IPC. The names are part of the host protocol and
 * must stay in sync with the provider's accepted status set.
 */
internal enum class ChromeMenuStatus(val wireName: String) {
    NOT_INSTALLED("NOT_INSTALLED"),
    ARMED("ARMED"),
    INSERTED("INSERTED"),
    CLICKED("CLICKED"),
    UNSUPPORTED("UNSUPPORTED"),
    FAILED("FAILED"),
    ID_CONFLICT("ID_CONFLICT"),
}

/** Bounded failure detail; the manager never receives a free-form exception message. */
internal enum class ChromeMenuError(val managerCode: String) {
    BINDINGS("MENU_BINDINGS"),
    HOOK("MENU_HOOK"),
    ID_CONFLICT("MENU_ID_CONFLICT"),
}

internal object MenuSpec {
    /**
     * Not an Android resource id. Chrome only forwards the model id to the activity's
     * onMenuOrKeyboardAction, which this adapter intercepts before the host sees it.
     */
    const val ITEM_ID: Int = 0x0CEC0001

    /**
     * Matches Chrome's own extensions entry where Chrome has one. The count is only a bounded
     * cached hint; zero or unknown counts keep the plain localized label.
     */
    fun title(enabledCount: Int?, chinese: Boolean): String {
        val base = if (chinese) "扩展程序" else "Extensions"
        return if (enabledCount != null && enabledCount in 1..9_999) "$base ($enabledCount)" else base
    }
}

internal enum class InsertionSkip {
    NO_TAB,
    INCOGNITO,
    ID_CONFLICT,
}

internal sealed interface InsertionDecision {
    data object Insert : InsertionDecision
    data class Skip(val reason: InsertionSkip) : InsertionDecision
}

/**
 * Pure insertion policy. The caller obtains these facts from the host binding; a missing or
 * unverifiable tab is treated as "no tab" and leaves the menu untouched.
 */
internal fun decideInsertion(
    hasTab: Boolean,
    incognito: Boolean,
    existingIds: Collection<Int>,
): InsertionDecision = when {
    !hasTab -> InsertionDecision.Skip(InsertionSkip.NO_TAB)
    incognito -> InsertionDecision.Skip(InsertionSkip.INCOGNITO)
    MenuSpec.ITEM_ID in existingIds -> InsertionDecision.Skip(InsertionSkip.ID_CONFLICT)
    else -> InsertionDecision.Insert
}

/**
 * A colliding host item can carry the same integer id. Only the click that follows a build where
 * CEM actually added its own item is consumed; every other path falls through to Chrome.
 */
internal fun shouldConsumeMenuAction(itemId: Int, insertedInThisActivity: Boolean): Boolean =
    itemId == MenuSpec.ITEM_ID && insertedInThisActivity

/** Forwards only changes and never lets a diagnostics callback break a Chrome hook. */
internal class MenuStatusSink(
    private val callback: (ChromeMenuStatus, ChromeMenuError?) -> Unit,
) {
    private var last: Pair<ChromeMenuStatus, ChromeMenuError?>? = null

    @Synchronized
    fun report(status: ChromeMenuStatus, error: ChromeMenuError? = null) {
        val next = status to error
        if (next == last) return
        last = next
        try {
            callback(status, error)
        } catch (_: Exception) {
            // Diagnostics are best-effort; the host menu path must remain unaffected.
        } catch (_: LinkageError) {
            // Same as above.
        }
    }
}
