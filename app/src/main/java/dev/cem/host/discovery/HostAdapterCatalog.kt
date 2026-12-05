package dev.cem.host.discovery

/**
 * Audited reflection anchors for one exact Chrome build. Chrome is R8 optimized, so every obfuscated
 * class, method, and field name is pinned per build; nothing is inherited from another profile.
 */
internal data class MenuAnchorProfile(
    val activity: String,
    val tab: String,
    val tabProvider: String,
    val propertyModel: String,
    val gurl: String,
    val tabUrl: String,
    val gurlCanonical: String,
    val helper: String,
    val keySet: String,
    val listItem: String,
    val theme: String,
    val delegateBase: String,
    val modelList: String,
    val delegateCreate: String,
    val menuAction: String,
    val menuActionParam: String,
    val buildBase: String,
    val buildBaseReturn: String,
    val buildModel: String,
    val buildList: String,
    val createStandardItem: String,
    val setObject: String,
    val providerGet: String,
    val tabIsIncognito: String,
    val listSize: String,
    val listGet: String,
    val listAdd: String,
    val themeField: String,
    val tabProviderField: String,
    val contextField: String,
    val modelDataField: String,
    val itemTypeField: String,
    val itemModelField: String,
    val idKeyField: String,
    val titleKeyField: String,
    val iconKeyField: String,
)

/** Host ABI deltas that are safe to parameterize; all other anchors are shared and exact. */
internal data class HostAnchorProfile(
    val hostIdClass: String,
    val tabDestroy: TabDestroyShape,
)

internal enum class TabDestroyShape {
    /** Historical Chrome 158 shape: destroyInternal(int, boolean) : boolean. Not used by current profiles. */
    INT_BOOL_TO_BOOL,

    /** Chrome 158.0.8127.42 and .107: destroyInternal(boolean) : int. */
    BOOL_TO_INT,
}

internal enum class BuildEvidence(val wireName: String) {
    VERIFIED("VERIFIED"),
    AUDITED("AUDITED"),

    /** Resolved structurally from this exact build's DEX by the Adaptive Hook Engine. */
    ADAPTED("ADAPTED"),
}

internal data class AdapterProfile(
    val target: ChromeBuildTarget,
    val menu: MenuAnchorProfile,
    val host: HostAnchorProfile,
    val evidence: BuildEvidence,
) {
    val profileId: String get() = "${target.versionName}/${target.versionCode}"
}

/**
 * Adapter profiles are about structure, not execution permission. A supported profile only means the
 * pinned reflection anchors match the signed APK set; production execution remains gated separately
 * by the Capability Registry and the existing Runtime/Host contracts.
 */
internal object HostAdapterCatalog {
    const val PACKAGE = "com.android.chrome"
    const val ADAPTER_ID = "CHROME_158"
    const val ARM64 = "arm64-v8a"
    const val VERIFIED_SDK = 37
    const val SIGNER_SHA256 = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83"

    private val SHARED_MENU = MenuAnchorProfile(
        activity = "org.chromium.chrome.browser.ChromeTabbedActivity",
        tab = "org.chromium.chrome.browser.tab.Tab",
        tabProvider = "org.chromium.chrome.browser.ActivityTabProvider",
        propertyModel = "org.chromium.ui.modelutil.PropertyModel",
        gurl = "org.chromium.url.GURL",
        tabUrl = "getUrl",
        gurlCanonical = "k",
        helper = "wx0",
        keySet = "sx0",
        listItem = "zxf",
        theme = "tx0",
        delegateBase = "jy0",
        modelList = "ayf",
        delegateCreate = "i2",
        menuAction = "S2",
        menuActionParam = "ogh",
        buildBase = "a",
        buildBaseReturn = "yul",
        buildModel = "a",
        buildList = "f",
        createStandardItem = "n",
        setObject = "s",
        providerGet = "f",
        tabIsIncognito = "isIncognito",
        listSize = "size",
        listGet = "get",
        listAdd = "add",
        themeField = "q",
        tabProviderField = "c",
        contextField = "a",
        modelDataField = "b",
        itemTypeField = "a",
        itemModelField = "b",
        idKeyField = "a",
        titleKeyField = "b",
        iconKeyField = "l",
    )

    private val RELEASE_42 = AdapterProfile(
        target = ChromeBuildTarget("158.0.8127.42", 812704204L, SIGNER_SHA256),
        menu = SHARED_MENU,
        host = HostAnchorProfile(hostIdClass = "tsb", tabDestroy = TabDestroyShape.BOOL_TO_INT),
        evidence = BuildEvidence.VERIFIED,
    )

    // Audited from the same signed Play ARM64 split set after the 158.0.8127.107 update.
    // R8 changed four menu anchors and the host frame-id class; destroyInternal(Z)I is shared.
    private val RELEASE_107 = AdapterProfile(
        target = ChromeBuildTarget("158.0.8127.107", 812710704L, SIGNER_SHA256),
        menu = SHARED_MENU.copy(
            menuActionParam = "rgh",
            listItem = "cyf",
            modelList = "dyf",
            buildBaseReturn = "bvl",
        ),
        host = HostAnchorProfile(hostIdClass = "wsb", tabDestroy = TabDestroyShape.BOOL_TO_INT),
        evidence = BuildEvidence.AUDITED,
    )

    val profiles: List<AdapterProfile> = listOf(RELEASE_42, RELEASE_107)

    fun profile(versionName: String?, versionCode: Long): AdapterProfile? = profiles.firstOrNull {
        it.target.versionName == versionName && it.target.versionCode == versionCode
    }

    fun menuProfile(versionName: String?, versionCode: Long): MenuAnchorProfile? =
        profile(versionName, versionCode)?.menu
}
