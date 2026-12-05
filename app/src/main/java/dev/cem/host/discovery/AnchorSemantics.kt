package dev.cem.host.discovery

/**
 * Semantic identities for host anchors. A hook is requested by what it means, never by an
 * obfuscated name. The resolver turns these identities into concrete class/method/field
 * references for one installed build and proves each binding before anything is installed.
 */
internal enum class AnchorId(val wireName: String) {
    // Activity / tab lifecycle.
    TAB_IMPL_CLASS("tab.impl.class"),
    TAB_SHOW("tab.show"),
    TAB_DESTROY("tab.destroy"),
    TAB_IS_DESTROYED("tab.isDestroyed"),
    TAB_WEB_CONTENTS("tab.webContents"),
    TAB_PROFILE("tab.profile"),
    TAB_IS_INCOGNITO("tab.isIncognito"),
    TAB_URL("tab.url"),

    // WebContents and navigation lifecycle.
    CONTENTS_CLASS("contents.class"),
    CONTENTS_IS_INCOGNITO("contents.isIncognito"),
    CONTENTS_IS_DESTROYED("contents.isDestroyed"),
    CONTENTS_MAIN_FRAME("contents.mainFrame"),
    OBSERVER_PROXY("observer.proxy"),
    OBSERVER_TITLE_SET("observer.titleWasSet"),
    OBSERVER_NAV_START("observer.navigationStart"),
    OBSERVER_NAV_FINISH("observer.navigationFinish"),
    OBSERVER_PRIMARY_PAGE_CHANGED("observer.primaryPageChanged"),
    OBSERVER_DOCUMENT_LOADED("observer.documentLoaded"),
    OBSERVER_ELEMENT_AVAILABLE("observer.documentElementAvailable"),
    OBSERVER_FINISH_LOAD("observer.finishLoad"),
    OBSERVER_CONTENTS_DESTROYED("observer.webContentsDestroyed"),
    OBSERVER_RENDER_PROCESS_GONE("observer.renderProcessGone"),
    OBSERVER_FRAME_CREATED("observer.renderFrameCreated"),
    OBSERVER_FRAME_DELETED("observer.renderFrameDeleted"),

    // RenderFrameHost identity and execution.
    FRAME_CLASS("frame.class"),
    FRAME_IMPL_CLASS("frame.impl.class"),
    FRAME_HOST_ID("frame.hostId"),
    FRAME_HOST_ID_FIELD_A("frame.hostId.child"),
    FRAME_HOST_ID_FIELD_B("frame.hostId.routing"),
    FRAME_COMMITTED_URL("frame.committedUrl"),
    FRAME_IS_INCOGNITO("frame.isIncognito"),
    FRAME_EXECUTE_ISOLATED("frame.executeIsolated"),
    FRAME_CHILD_FRAMES("frame.childFrames"),

    // Callback types.
    JAVASCRIPT_CALLBACK("callback.javascript"),
    JAVASCRIPT_CALLBACK_METHOD("callback.javascript.onResult"),

    // URL value object.
    GURL_CLASS("gurl.class"),
    GURL_CONSTRUCTOR("gurl.constructor"),
    GURL_SPEC_FIELD("gurl.specField"),
    GURL_VALID_FIELD("gurl.validField"),
    GURL_CANONICAL("gurl.canonical"),

    // Menu anchors.
    MENU_ACTIVITY("menu.activity"),
    MENU_ACTION("menu.action"),
    MENU_ACTION_PARAM("menu.actionParam"),
    MENU_DELEGATE_CREATE("menu.delegateCreate"),
    MENU_DELEGATE_BASE("menu.delegateBase"),
    MENU_BUILD_LIST("menu.buildList"),
    MENU_MODEL_LIST("menu.modelList"),
    MENU_LIST_ADD("menu.listAdd"),
    MENU_LIST_GET("menu.listGet"),
    MENU_LIST_SIZE("menu.listSize"),
    MENU_ITEM_FACTORY("menu.itemFactory"),
    MENU_ITEM_CLASS("menu.itemClass"),
    MENU_ITEM_TYPE_FIELD("menu.itemTypeField"),
    MENU_ITEM_MODEL_FIELD("menu.itemModelField"),
    MENU_HELPER("menu.helper"),
    MENU_BUILD_BASE("menu.buildBase"),
    MENU_BUILD_BASE_RETURN("menu.buildBaseReturn"),
    MENU_BUILD_MODEL("menu.buildModel"),
    MENU_KEY_SET("menu.keySet"),
    MENU_ID_KEY("menu.idKey"),
    MENU_TITLE_KEY("menu.titleKey"),
    MENU_ICON_KEY("menu.iconKey"),
    MENU_SET_OBJECT("menu.setObject"),
    MENU_MODEL_DATA_FIELD("menu.modelDataField"),
    MENU_THEME("menu.theme"),
    MENU_THEME_FIELD("menu.themeField"),
    MENU_PROVIDER("menu.provider"),
    MENU_PROVIDER_FIELD("menu.providerField"),
    MENU_PROVIDER_GET("menu.providerGet"),
    MENU_CONTEXT_FIELD("menu.contextField"),
    MENU_TAB_IS_INCOGNITO("menu.tabIsIncognito"),
    MENU_TAB_URL("menu.tabUrl"),
}

internal enum class AnchorDomain(val wireName: String) {
    HOST("host"),
    MENU("menu"),
    EXECUTION("execution"),
}

internal enum class AnchorKind(val wireName: String) {
    CLASS("CLASS"),
    METHOD("METHOD"),
    FIELD("FIELD"),
    CONSTRUCTOR("CONSTRUCTOR"),
}

/**
 * How strongly a binding was established. The caller decides whether the result is enough for a
 * given feature; nothing here grants execution permission by itself.
 */
internal enum class BindingEvidence(val wireName: String, val rank: Int) {
    /** Structure selected exactly one candidate: inheritance, descriptors, field types, relations. */
    STRUCTURAL_UNIQUE("STRUCTURAL_UNIQUE", 4),

    /** The exact audited name on the audited build, with its audited descriptor. */
    CATALOG_EXACT("CATALOG_EXACT", 4),

    /** Structure found several equally good candidates; the hook is refused. */
    STRUCTURAL_AMBIGUOUS("STRUCTURAL_AMBIGUOUS", 2),

    /** A literal pinned name without an independent structural rule; never used to install. */
    NAME_ONLY("NAME_ONLY", 1),

    /** Nothing matched. */
    NONE("NONE", 0),
}

internal enum class AnchorFailure(val wireName: String) {
    NONE("NONE"),
    CLASS_MISSING("CLASS_MISSING"),
    MEMBER_MISSING("MEMBER_MISSING"),
    SHAPE_MISMATCH("SHAPE_MISMATCH"),
    AMBIGUOUS("AMBIGUOUS"),
    UNSUPPORTED("UNSUPPORTED"),
}

/** One resolved anchor. [detail] is bounded and never contains host object values or user data. */
internal data class AnchorBinding(
    val id: AnchorId,
    val domain: AnchorDomain,
    val evidence: BindingEvidence,
    val failure: AnchorFailure,
    val kind: AnchorKind = AnchorKind.METHOD,
    val className: String? = null,
    val memberName: String? = null,
    val parameterDescriptors: List<String> = emptyList(),
    val returnDescriptor: String? = null,
    val static: Boolean = false,
    /** Number of structural candidates examined; 1 for catalog-exact matches. */
    val candidates: Int = 1,
    val detail: String? = null,
) {
    val resolved: Boolean
        get() = failure == AnchorFailure.NONE &&
            (evidence == BindingEvidence.STRUCTURAL_UNIQUE || evidence == BindingEvidence.CATALOG_EXACT) &&
            className != null

    val signature: String?
        get() {
            if (kind == AnchorKind.CLASS) return className
            val owner = className ?: return null
            val name = memberName ?: return null
            return when (kind) {
                AnchorKind.FIELD -> "$owner.$name:${returnDescriptor ?: "?"}"
                AnchorKind.CONSTRUCTOR -> "$owner.<init>(${parameterDescriptors.joinToString("")})V"
                AnchorKind.METHOD -> "$owner.$name(${parameterDescriptors.joinToString("")})${returnDescriptor ?: "?"}"
                AnchorKind.CLASS -> owner
            }
        }
}

/** A whole-build binding set. Each anchor is independent; one failure never hides another. */
internal data class AnchorBindingSet(
    val versionName: String?,
    val versionCode: Long?,
    val dexFingerprint: String?,
    val bindings: Map<AnchorId, AnchorBinding>,
    /** True when the build came from the audited catalog, so names may be taken as authoritative. */
    val catalogBuild: Boolean,
    val resolverVersion: Int = AnchorResolver.VERSION,
) {
    operator fun get(id: AnchorId): AnchorBinding = bindings[id] ?: AnchorBinding(
        id = id,
        domain = id.domain,
        evidence = BindingEvidence.NONE,
        failure = AnchorFailure.UNSUPPORTED,
        detail = "anchor was not evaluated",
    )

    val resolved: Set<AnchorId> get() = bindings.values.filter { it.resolved }.mapTo(linkedSetOf()) { it.id }

    fun failureCount(): Int = bindings.values.count { it.failure != AnchorFailure.NONE }

    /** Stable, compact summary for diagnostics: no names beyond bounded identifiers. */
    fun summary(): String = buildString {
        append("catalog=").append(if (catalogBuild) "yes" else "no")
        append(";resolved=").append(resolved.size).append('/').append(bindings.size)
        append(";failed=").append(failureCount())
        val failed = bindings.values.filter { it.failure != AnchorFailure.NONE }
            .map { "${it.id.wireName}=${it.failure.wireName}" }
            .sorted()
        if (failed.isNotEmpty()) append(";anchors=").append(failed.joinToString(",").take(512))
    }
}

internal val AnchorId.domain: AnchorDomain
    get() = when (this) {
        AnchorId.FRAME_EXECUTE_ISOLATED, AnchorId.JAVASCRIPT_CALLBACK, AnchorId.JAVASCRIPT_CALLBACK_METHOD ->
            AnchorDomain.EXECUTION

        in MENU_ANCHORS -> AnchorDomain.MENU

        else -> AnchorDomain.HOST
    }

internal val MENU_ANCHORS: Set<AnchorId> = setOf(
    AnchorId.MENU_ACTIVITY, AnchorId.MENU_ACTION, AnchorId.MENU_ACTION_PARAM,
    AnchorId.MENU_DELEGATE_CREATE, AnchorId.MENU_DELEGATE_BASE, AnchorId.MENU_BUILD_LIST,
    AnchorId.MENU_MODEL_LIST, AnchorId.MENU_LIST_ADD, AnchorId.MENU_LIST_GET,
    AnchorId.MENU_LIST_SIZE, AnchorId.MENU_ITEM_FACTORY, AnchorId.MENU_ITEM_CLASS,
    AnchorId.MENU_ITEM_TYPE_FIELD, AnchorId.MENU_ITEM_MODEL_FIELD, AnchorId.MENU_HELPER,
    AnchorId.MENU_BUILD_BASE, AnchorId.MENU_BUILD_BASE_RETURN, AnchorId.MENU_BUILD_MODEL,
    AnchorId.MENU_KEY_SET, AnchorId.MENU_ID_KEY, AnchorId.MENU_TITLE_KEY, AnchorId.MENU_ICON_KEY,
    AnchorId.MENU_SET_OBJECT, AnchorId.MENU_MODEL_DATA_FIELD, AnchorId.MENU_THEME,
    AnchorId.MENU_THEME_FIELD, AnchorId.MENU_PROVIDER, AnchorId.MENU_PROVIDER_FIELD,
    AnchorId.MENU_PROVIDER_GET, AnchorId.MENU_CONTEXT_FIELD, AnchorId.MENU_TAB_IS_INCOGNITO,
    AnchorId.MENU_TAB_URL,
)
