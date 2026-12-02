package dev.cem.runtime.install.crx

/** Redacted result of one background pass. No extension IDs, names or manifest data. */
internal data class StoreUpdateRunSummary(
    val checked: Int = 0,
    val updated: Int = 0,
    val needsApproval: Int = 0,
    val failed: Int = 0,
    val busy: Boolean = false,
)
