package dev.cem.host.discovery

/**
 * Bounded, human-readable diagnostics for one structural resolution pass.
 *
 * The text carries anchor identities, evidence grades, failure kinds and candidate counts only.
 * It never contains host object values, user data, URLs, extension identities or exception text,
 * so it can be logged and shown in the manager's diagnostics report unchanged.
 */
internal object AnchorDiagnostics {
    /**
     * Generous enough to carry one line for every anchor in the worst case (all refused with long
     * evidence names) while still far below anything that would burden the IPC bundle.
     */
    const val MAX_CHARS = 8_192

    /** Room for at most a `truncated=<up to 3 digits>` line. */
    private const val TRUNCATION_RESERVE = 16

    /**
     * One line per anchor, `id=evidence/failure/candidates`. Refused anchors come first, so a
     * bounded report never hides why adaptation stopped; within each group lines follow [AnchorId]
     * order. Whole lines are kept within [MAX_CHARS]; anything that does not fit is counted on a
     * final `truncated=N` line so the report stays both bounded and complete in meaning.
     */
    fun bindings(set: AnchorBindingSet): String {
        val header = "resolver=${set.resolverVersion};catalog=${if (set.catalogBuild) "yes" else "no"};" +
            "resolved=${set.resolved.size}/${set.bindings.size}"
        val ordered = set.bindings.values.sortedWith(
            compareBy<AnchorBinding> { it.failure == AnchorFailure.NONE }.thenBy { it.id.ordinal },
        )
        val lines = ArrayList<String>(set.bindings.size + 2)
        lines += header
        var used = header.length
        var omitted = 0
        ordered.forEach { binding ->
            val line = "${binding.id.wireName}=${binding.evidence.wireName}/" +
                "${binding.failure.wireName}/${binding.candidates}"
            if (used + 1 + line.length > MAX_CHARS - TRUNCATION_RESERVE) {
                omitted++
                return@forEach
            }
            lines += line
            used += 1 + line.length
        }
        if (omitted > 0) lines += "truncated=$omitted"
        return lines.joinToString("\n")
    }

    /** Compact single-line summary used in log events. */
    fun summary(set: AnchorBindingSet): String = set.summary().take(MAX_CHARS)

    /**
     * Report for a profile served from the persistent cache. The cache stores the coverage line
     * rather than every per-anchor line, so a cache hit still tells the manager which feature
     * domains are proven instead of showing an empty diagnostics field.
     */
    fun cacheReport(coverage: String): String {
        if (coverage.isEmpty()) return ""
        return "resolver=${AnchorResolver.VERSION};source=cache\ncoverage=$coverage".take(MAX_CHARS)
    }

    /** Allowed cache coverage text: bounded, enum-like, no free-form content. */
    val COVERAGE_PATTERN = Regex("[A-Za-z0-9_=;:.,\\-]{0,160}")

    /**
     * States which feature domains the resolved set actually covers, so the manager can show a
     * partial-adaptation status without running the features.
     */
    fun coverage(set: AnchorBindingSet): String {
        val menu = MENU_ANCHORS.all { set[it].resolved } && set[AnchorId.GURL_CANONICAL].resolved
        val host = set[AnchorId.FRAME_HOST_ID].resolved && set[AnchorId.TAB_DESTROY].resolved
        val execution = set[AnchorId.FRAME_EXECUTE_ISOLATED].resolved &&
            set[AnchorId.JAVASCRIPT_CALLBACK].resolved && set[AnchorId.JAVASCRIPT_CALLBACK_METHOD].resolved
        return "menu=${if (menu) "READY" else "OFF"};host=${if (host) "READY" else "OFF"};" +
            "execution=${if (execution) "READY" else "OFF"}"
    }
}
