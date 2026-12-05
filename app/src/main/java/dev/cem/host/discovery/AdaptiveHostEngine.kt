package dev.cem.host.discovery

import android.app.Application
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Turns a resolved semantic anchor set into a concrete [AdapterProfile] and provides the
 * unknown-build path of the Adaptive Hook Engine.
 *
 * The catalog stays the first choice for audited builds. When the installed build is not in the
 * catalog, the engine scans the installed APK set's DEX payloads off the main thread, resolves every
 * anchor from structure and bytecode semantics ([AnchorResolver] with no catalog), verifies the
 * resulting profile against the signed package facts, persists it under a bounded cache keyed by the
 * full build fingerprint plus resolver version, and only then enables the menu/host features that
 * the profile actually covers.
 *
 * Failure policy: any anchor that cannot be resolved is left unresolved and the features that need
 * it stay off; nothing is guessed and no audited name is reused across builds.
 */
internal object AnchorProfileBuilder {
    /** Menu profile, or null when any anchor the menu needs is unresolved. */
    fun menuProfile(set: AnchorBindingSet): MenuAnchorProfile? {
        if (MENU_ANCHORS.any { !set[it].resolved }) return null
        if (!set[AnchorId.GURL_CANONICAL].resolved) return null
        val missing = MENU_ANCHORS.filter { set[it].memberName == null && set[it].kind != AnchorKind.CLASS }
        if (missing.isNotEmpty()) return null
        fun member(id: AnchorId): String = set[id].memberName!!
        fun className(id: AnchorId): String = set[id].className!!
        return MenuAnchorProfile(
            activity = className(AnchorId.MENU_ACTIVITY),
            tab = AnchorResolver.TAB,
            tabProvider = className(AnchorId.MENU_PROVIDER),
            propertyModel = AnchorResolver.PROPERTY_MODEL,
            gurl = AnchorResolver.GURL,
            tabUrl = member(AnchorId.MENU_TAB_URL),
            gurlCanonical = member(AnchorId.GURL_CANONICAL),
            helper = className(AnchorId.MENU_HELPER),
            keySet = className(AnchorId.MENU_KEY_SET),
            listItem = className(AnchorId.MENU_ITEM_CLASS),
            theme = className(AnchorId.MENU_THEME),
            delegateBase = className(AnchorId.MENU_DELEGATE_BASE),
            modelList = className(AnchorId.MENU_MODEL_LIST),
            delegateCreate = member(AnchorId.MENU_DELEGATE_CREATE),
            menuAction = member(AnchorId.MENU_ACTION),
            menuActionParam = className(AnchorId.MENU_ACTION_PARAM),
            buildBase = member(AnchorId.MENU_BUILD_BASE),
            buildBaseReturn = className(AnchorId.MENU_BUILD_BASE_RETURN),
            buildModel = member(AnchorId.MENU_BUILD_MODEL),
            buildList = member(AnchorId.MENU_BUILD_LIST),
            createStandardItem = member(AnchorId.MENU_ITEM_FACTORY),
            setObject = member(AnchorId.MENU_SET_OBJECT),
            providerGet = member(AnchorId.MENU_PROVIDER_GET),
            tabIsIncognito = member(AnchorId.MENU_TAB_IS_INCOGNITO),
            listSize = member(AnchorId.MENU_LIST_SIZE),
            listGet = member(AnchorId.MENU_LIST_GET),
            listAdd = member(AnchorId.MENU_LIST_ADD),
            themeField = member(AnchorId.MENU_THEME_FIELD),
            tabProviderField = member(AnchorId.MENU_PROVIDER_FIELD),
            contextField = member(AnchorId.MENU_CONTEXT_FIELD),
            modelDataField = member(AnchorId.MENU_MODEL_DATA_FIELD),
            itemTypeField = member(AnchorId.MENU_ITEM_TYPE_FIELD),
            itemModelField = member(AnchorId.MENU_ITEM_MODEL_FIELD),
            idKeyField = member(AnchorId.MENU_ID_KEY),
            titleKeyField = member(AnchorId.MENU_TITLE_KEY),
            iconKeyField = member(AnchorId.MENU_ICON_KEY),
        )
    }

    /** Host profile, or null when the frame identity or destroy shape is unresolved. */
    fun hostProfile(set: AnchorBindingSet): HostAnchorProfile? {
        if (!set[AnchorId.FRAME_HOST_ID].resolved || !set[AnchorId.TAB_DESTROY].resolved) return null
        val id = set[AnchorId.FRAME_HOST_ID]
        val hostIdClass = when (id.kind) {
            AnchorKind.METHOD -> id.returnDescriptor?.let(ClassGraph::dotted) ?: return null
            else -> id.className ?: return null
        }
        val shape = when (set[AnchorId.TAB_DESTROY].detail) {
            TabDestroyShape.BOOL_TO_INT.name -> TabDestroyShape.BOOL_TO_INT
            TabDestroyShape.INT_BOOL_TO_BOOL.name -> TabDestroyShape.INT_BOOL_TO_BOOL
            else -> return null
        }
        return HostAnchorProfile(hostIdClass = hostIdClass, tabDestroy = shape)
    }

    fun profile(set: AnchorBindingSet, target: ChromeBuildTarget): AdapterProfile? {
        val menu = menuProfile(set) ?: return null
        val host = hostProfile(set) ?: return null
        return AdapterProfile(target = target, menu = menu, host = host, evidence = BuildEvidence.ADAPTED)
    }
}

/**
 * Engine-side export of a binding set in the schema `tools/anchor_audit.py compare` consumes, so the
 * device resolution and the independent offline audit can be compared anchor by anchor.
 */
internal object AnchorExport {
    fun toJson(set: AnchorBindingSet): String = buildJsonObject {
        put("schema_version", "1.0")
        put(
            "tool",
            buildJsonObject {
                put("name", "cem-host")
                put("resolverVersion", set.resolverVersion)
            },
        )
        put(
            "build",
            buildJsonObject {
                put("versionName", set.versionName)
                put("versionCode", set.versionCode)
                put("dexFingerprint", set.dexFingerprint)
                put("catalog", set.catalogBuild)
            },
        )
        put(
            "bindings",
            buildJsonObject {
                for (id in AnchorId.entries) {
                    val binding = set[id]
                    put(
                        id.wireName,
                        buildJsonObject {
                            put("resolved", binding.resolved)
                            put("evidence", binding.evidence.wireName)
                            put("failure", binding.failure.wireName)
                            put("kind", binding.kind.wireName)
                            put("class", binding.className)
                            put("member", binding.memberName)
                            put("params", binding.parameterDescriptors.joinToString(""))
                            put("return", binding.returnDescriptor)
                            put("static", binding.static)
                            put("candidates", binding.candidates)
                        },
                    )
                }
            },
        )
    }.toString()
}

/**
 * Bounded persistent cache for adapted profiles. Entries are keyed by resolver version + version
 * code + DEX fingerprint, so a Chrome update, a split change, or a resolver rule change invalidates
 * the entry. Files live in the host's cache directory (never user data), are written atomically, and
 * are pruned to a fixed count. Corrupt or mismatched entries are ignored, never trusted.
 */
internal class AdaptiveAnchorCache(
    private val directory: File,
    private val maxEntries: Int = 4,
) {
    /**
     * A cached profile plus the bounded coverage line the scan recorded for it. Coverage is
     * recomputed by the scan and stored so a cache hit can still report which feature domains
     * were proven without re-reading the DEX.
     */
    data class Cached(val profile: AdapterProfile, val coverage: String)

    fun load(target: ChromeBuildTarget, dexFingerprint: String?): Cached? {
        val file = fileFor(target, dexFingerprint) ?: return null
        if (!file.isFile) return null
        return try {
            val root = Json.parseToJsonElement(file.readText()).jsonObject
            if (root["schema"]?.jsonPrimitive?.intOrNull != SCHEMA) return null
            if (root["resolverVersion"]?.jsonPrimitive?.intOrNull != AnchorResolver.VERSION) return null
            if (root.string("versionName") != target.versionName) return null
            if (root["versionCode"]?.jsonPrimitive?.longOrNull != target.versionCode) return null
            if (root.string("signerSha256") != target.signerSha256) return null
            val menuJson = root["menu"]?.jsonObject ?: return null
            val hostJson = root["host"]?.jsonObject ?: return null
            val menu = MenuAnchorProfile(
                activity = menuJson.string("activity") ?: return null,
                tab = menuJson.string("tab") ?: return null,
                tabProvider = menuJson.string("tabProvider") ?: return null,
                propertyModel = menuJson.string("propertyModel") ?: return null,
                gurl = menuJson.string("gurl") ?: return null,
                tabUrl = menuJson.string("tabUrl") ?: return null,
                gurlCanonical = menuJson.string("gurlCanonical") ?: return null,
                helper = menuJson.string("helper") ?: return null,
                keySet = menuJson.string("keySet") ?: return null,
                listItem = menuJson.string("listItem") ?: return null,
                theme = menuJson.string("theme") ?: return null,
                delegateBase = menuJson.string("delegateBase") ?: return null,
                modelList = menuJson.string("modelList") ?: return null,
                delegateCreate = menuJson.string("delegateCreate") ?: return null,
                menuAction = menuJson.string("menuAction") ?: return null,
                menuActionParam = menuJson.string("menuActionParam") ?: return null,
                buildBase = menuJson.string("buildBase") ?: return null,
                buildBaseReturn = menuJson.string("buildBaseReturn") ?: return null,
                buildModel = menuJson.string("buildModel") ?: return null,
                buildList = menuJson.string("buildList") ?: return null,
                createStandardItem = menuJson.string("createStandardItem") ?: return null,
                setObject = menuJson.string("setObject") ?: return null,
                providerGet = menuJson.string("providerGet") ?: return null,
                tabIsIncognito = menuJson.string("tabIsIncognito") ?: return null,
                listSize = menuJson.string("listSize") ?: return null,
                listGet = menuJson.string("listGet") ?: return null,
                listAdd = menuJson.string("listAdd") ?: return null,
                themeField = menuJson.string("themeField") ?: return null,
                tabProviderField = menuJson.string("tabProviderField") ?: return null,
                contextField = menuJson.string("contextField") ?: return null,
                modelDataField = menuJson.string("modelDataField") ?: return null,
                itemTypeField = menuJson.string("itemTypeField") ?: return null,
                itemModelField = menuJson.string("itemModelField") ?: return null,
                idKeyField = menuJson.string("idKeyField") ?: return null,
                titleKeyField = menuJson.string("titleKeyField") ?: return null,
                iconKeyField = menuJson.string("iconKeyField") ?: return null,
            )
            val host = HostAnchorProfile(
                hostIdClass = hostJson.string("hostIdClass") ?: return null,
                tabDestroy = TabDestroyShape.valueOf(hostJson.string("tabDestroy") ?: return null),
            )
            val coverage = root.string("coverage")
                ?.takeIf { AnchorDiagnostics.COVERAGE_PATTERN.matches(it) }
                .orEmpty()
            Cached(
                AdapterProfile(target = target, menu = menu, host = host, evidence = BuildEvidence.ADAPTED),
                coverage,
            )
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull

    /** Loads by cache fingerprint; the signer is re-proved against the current target. */
    fun loadFor(fingerprint: ChromeBuildFingerprint): AdapterProfile? =
        loadForCached(fingerprint)?.profile

    fun loadForCached(fingerprint: ChromeBuildFingerprint): Cached? {
        val target = ChromeBuildTarget(
            versionName = fingerprint.versionName,
            versionCode = fingerprint.versionCode,
            signerSha256 = fingerprint.signerSha256 ?: return null,
        )
        return load(target, fingerprint.dexFingerprintSha256)
    }

    fun store(profile: AdapterProfile, dexFingerprint: String?, coverage: String = "") {
        val target = profile.target
        val file = fileFor(target, dexFingerprint) ?: return
        try {
            directory.mkdirs()
            val menu = profile.menu
            val json = buildJsonObject {
                put("schema", SCHEMA)
                put("resolverVersion", AnchorResolver.VERSION)
                put("versionName", target.versionName)
                put("versionCode", target.versionCode)
                put("signerSha256", target.signerSha256)
                if (coverage.isNotEmpty() && AnchorDiagnostics.COVERAGE_PATTERN.matches(coverage)) {
                    put("coverage", coverage)
                }
                put(
                    "menu",
                    buildJsonObject {
                        put("activity", menu.activity)
                        put("tab", menu.tab)
                        put("tabProvider", menu.tabProvider)
                        put("propertyModel", menu.propertyModel)
                        put("gurl", menu.gurl)
                        put("tabUrl", menu.tabUrl)
                        put("gurlCanonical", menu.gurlCanonical)
                        put("helper", menu.helper)
                        put("keySet", menu.keySet)
                        put("listItem", menu.listItem)
                        put("theme", menu.theme)
                        put("delegateBase", menu.delegateBase)
                        put("modelList", menu.modelList)
                        put("delegateCreate", menu.delegateCreate)
                        put("menuAction", menu.menuAction)
                        put("menuActionParam", menu.menuActionParam)
                        put("buildBase", menu.buildBase)
                        put("buildBaseReturn", menu.buildBaseReturn)
                        put("buildModel", menu.buildModel)
                        put("buildList", menu.buildList)
                        put("createStandardItem", menu.createStandardItem)
                        put("setObject", menu.setObject)
                        put("providerGet", menu.providerGet)
                        put("tabIsIncognito", menu.tabIsIncognito)
                        put("listSize", menu.listSize)
                        put("listGet", menu.listGet)
                        put("listAdd", menu.listAdd)
                        put("themeField", menu.themeField)
                        put("tabProviderField", menu.tabProviderField)
                        put("contextField", menu.contextField)
                        put("modelDataField", menu.modelDataField)
                        put("itemTypeField", menu.itemTypeField)
                        put("itemModelField", menu.itemModelField)
                        put("idKeyField", menu.idKeyField)
                        put("titleKeyField", menu.titleKeyField)
                        put("iconKeyField", menu.iconKeyField)
                    },
                )
                put(
                    "host",
                    buildJsonObject {
                        put("hostIdClass", profile.host.hostIdClass)
                        put("tabDestroy", profile.host.tabDestroy.name)
                    },
                )
            }
            val temp = File(directory, file.name + ".tmp")
            temp.writeText(json.toString())
            if (!temp.renameTo(file)) {
                file.delete()
                temp.renameTo(file)
            }
            prune()
        } catch (_: Exception) {
            // A cache write failure never affects the live adaptation.
        }
    }

    fun fileFor(target: ChromeBuildTarget, dexFingerprint: String?): File? {
        val fingerprint = dexFingerprint?.takeIf { it.matches(SHA256) } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${AnchorResolver.VERSION}:${target.versionCode}:$fingerprint".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(directory, "anchors-$digest.json")
    }

    private fun prune() {
        val entries = directory.listFiles { file -> file.isFile && file.name.startsWith("anchors-") }
            ?: return
        if (entries.size <= maxEntries) return
        entries.sortedBy { it.lastModified() }
            .take(entries.size - maxEntries)
            .forEach { it.delete() }
    }

    private companion object {
        const val SCHEMA = 1
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}

internal data class AdaptiveScanRequest(
    val target: ChromeBuildTarget,
    val dexFingerprint: String?,
    val apks: List<File>,
    val cache: AdaptiveAnchorCache,
)

internal sealed interface AdaptiveScanResult {
    /**
     * [diagnostics] is the bounded per-anchor report from the pass that produced the profile; it is
     * empty when the profile came from the persistent cache (the cache stores [summary] instead).
     */
    data class Adapted(
        val profile: AdapterProfile,
        val summary: String,
        val cached: Boolean,
        val diagnostics: String = "",
    ) : AdaptiveScanResult

    data class Failed(
        val reason: String,
        val summary: String,
        val diagnostics: String = "",
    ) : AdaptiveScanResult
}

/**
 * Background scanner for unknown Chrome builds. One scan at a time, daemon thread, never on the
 * browser UI thread. Reads only the APK/DEX payloads, resolves anchors with no catalog, and returns
 * a profile only when every anchor the menu needs was proved. Results are logged as bounded
 * counters, never host objects or user data.
 */
internal class AdaptiveHostScanner(
    private val cache: AdaptiveAnchorCache,
) {
    private val running = AtomicBoolean()

    val isScanning: Boolean get() = running.get()

    fun scan(
        target: ChromeBuildTarget,
        dexFingerprint: String?,
        apks: List<File>,
        onResult: (AdaptiveScanResult) -> Unit,
    ) {
        if (!running.compareAndSet(false, true)) return
        Thread({
            val result = try {
                scanOnce(AdaptiveScanRequest(target, dexFingerprint, apks, cache))
            } catch (_: Exception) {
                AdaptiveScanResult.Failed("SCAN_FAILED", "scan=exception")
            } catch (_: LinkageError) {
                AdaptiveScanResult.Failed("SCAN_FAILED", "scan=linkage")
            } finally {
                running.set(false)
            }
            try {
                onResult(result)
            } catch (_: Exception) {
                // A listener failure never escapes the scan thread.
            }
        }, "cem-adaptive-scan").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }.start()
    }

    private fun scanOnce(request: AdaptiveScanRequest): AdaptiveScanResult {
        cache.load(request.target, request.dexFingerprint)?.let { cached ->
            return AdaptiveScanResult.Adapted(
                cached.profile,
                "source=cache;resolver=${AnchorResolver.VERSION}",
                cached = true,
                diagnostics = AnchorDiagnostics.cacheReport(cached.coverage),
            )
        }
        val graph = DexClassGraph.load(request.apks)
            ?: return AdaptiveScanResult.Failed("DEX_UNAVAILABLE", "source=scan;graph=none")
        val bindings = AnchorResolver.resolve(
            graph,
            versionName = request.target.versionName,
            versionCode = request.target.versionCode,
            dexFingerprint = request.dexFingerprint,
            catalog = null,
        )
        val profile = AnchorProfileBuilder.profile(bindings, request.target)
        val summary = AnchorDiagnostics.summary(bindings)
        val diagnostics = AnchorDiagnostics.bindings(bindings)
        return if (profile == null) {
            AdaptiveScanResult.Failed("ANCHORS_INCOMPLETE", "source=scan;$summary", diagnostics)
        } else {
            cache.store(profile, request.dexFingerprint, AnchorDiagnostics.coverage(bindings))
            AdaptiveScanResult.Adapted(profile, "source=scan;$summary", cached = false, diagnostics)
        }
    }
}

/** Installed Chrome APK files (base + splits) for DEX scanning; never extracted or executed. */
internal fun installedChromeApks(app: Application): List<File> {
    val info = app.applicationInfo ?: return emptyList()
    val files = ArrayList<File>(8)
    info.sourceDir?.takeIf { it.isNotBlank() }?.let { files += File(it) }
    val splits = info.splitSourceDirs.orEmpty()
    for (path in splits) {
        if (path.isNotBlank()) files += File(path)
    }
    return files.distinctBy { it.absolutePath }.filter { it.isFile }
}
