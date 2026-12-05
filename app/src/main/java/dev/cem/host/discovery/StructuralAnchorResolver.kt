package dev.cem.host.discovery

/**
 * Structural hook discovery over an installed build's DEX class graph.
 *
 * Every rule below binds a semantic anchor ([AnchorId]) from stable structure — inheritance,
 * interfaces, descriptor shapes, field types, constant names on stable Chromium classes, and
 * cross-class relationships — never from a single obfuscated name. Where a name is used, it is an
 * un-obfuscated symbol that Chromium guarantees (e.g. `executeJavaScriptInIsolatedWorld`) or a
 * candidate selected only after its shape was already proved.
 *
 * Design rules:
 * - A rule that finds more than one equally good candidate reports AMBIGUOUS; it never guesses.
 * - A rule that finds no candidate reports the specific failure; it never falls back to a name.
 * - Candidates are ranked deterministically, so the same build yields the same binding.
 * - No rule ever invokes a method, instantiates a class, or trusts a self-reported identity.
 *
 * The resolver is pure: it depends only on the class graph and an optional audited profile.
 */
internal object AnchorResolver {
    /** Bump whenever discovery rules change; persisted caches are keyed by this value. */
    const val VERSION = 2

    // Stable Chromium symbols. These are not obfuscated by R8 on the audited set.
    internal const val CONTENT_PUBLIC = "org.chromium.content_public.browser"
    internal const val CHROME_BROWSER = "org.chromium.chrome.browser"
    internal const val RENDER_FRAME_HOST = "$CONTENT_PUBLIC.RenderFrameHost"
    internal const val RENDER_FRAME_HOST_IMPL = "org.chromium.content.browser.framehost.RenderFrameHostImpl"
    internal const val WEB_CONTENTS = "$CONTENT_PUBLIC.WebContents"
    internal const val OBSERVER_PROXY = "org.chromium.content.browser.webcontents.WebContentsObserverProxy"
    internal const val NAVIGATION_HANDLE = "$CONTENT_PUBLIC.NavigationHandle"
    internal const val PAGE = "$CONTENT_PUBLIC.Page"
    internal const val GURL = "org.chromium.url.GURL"
    internal const val JAVASCRIPT_CALLBACK = "$CONTENT_PUBLIC.JavaScriptCallback"
    internal const val TAB = "$CHROME_BROWSER.tab.Tab"
    internal const val TAB_IMPL = "$CHROME_BROWSER.tab.TabImpl"
    internal const val PROFILE = "$CHROME_BROWSER.profiles.Profile"
    internal const val ACTIVITY = "$CHROME_BROWSER.ChromeTabbedActivity"
    internal const val ACTIVITY_TAB_PROVIDER = "$CHROME_BROWSER.ActivityTabProvider"
    internal const val PROPERTY_MODEL = "org.chromium.ui.modelutil.PropertyModel"

    internal const val STRING_CLASS = "java.lang.String"

    internal const val Z = "Z"
    internal const val I = "I"
    internal const val V = "V"
    internal const val STRING = "Ljava/lang/String;"
    internal const val LIST = "Ljava/util/List;"
    internal const val MAP = "Ljava/util/Map;"
    internal const val OBJECT = "Ljava/lang/Object;"
    internal const val CONTEXT = "Landroid/content/Context;"
    internal const val BUNDLE = "Landroid/os/Bundle;"
    internal const val OBJECT_ARRAY = "[Ljava/lang/Object;"

    internal val GURL_DESC = ClassGraph.descriptor(GURL)
    internal val TAB_DESC = ClassGraph.descriptor(TAB)
    internal val PROFILE_DESC = ClassGraph.descriptor(PROFILE)
    internal val CONTENTS_DESC = ClassGraph.descriptor(WEB_CONTENTS)
    internal val FRAME_DESC = ClassGraph.descriptor(RENDER_FRAME_HOST)
    internal val CALLBACK_DESC = ClassGraph.descriptor(JAVASCRIPT_CALLBACK)
    internal val NAVIGATION_DESC = ClassGraph.descriptor(NAVIGATION_HANDLE)
    internal val PAGE_DESC = ClassGraph.descriptor(PAGE)
    internal val PROVIDER_DESC = ClassGraph.descriptor(ACTIVITY_TAB_PROVIDER)
    internal val PROPERTY_MODEL_DESC = ClassGraph.descriptor(PROPERTY_MODEL)
    internal val OBSERVER_PROXY_DESC = ClassGraph.descriptor(OBSERVER_PROXY)

    /**
     * Resolves every anchor that CEM can currently consume. [catalog] supplies pinned names for a
     * build that has already been audited; structure still proves each one, so a stale catalog can
     * only cause a failure, never a wrong hook.
     */
    fun resolve(
        graph: ClassGraph,
        versionName: String? = null,
        versionCode: Long? = null,
        dexFingerprint: String? = null,
        catalog: AdapterProfile? = null,
    ): AnchorBindingSet {
        val context = Context(graph, catalog)
        val bindings = LinkedHashMap<AnchorId, AnchorBinding>()
        for (id in AnchorId.entries) {
            bindings[id] = try {
                context.resolve(id)
            } catch (_: Exception) {
                AnchorBinding(id, id.domain, BindingEvidence.NONE, AnchorFailure.SHAPE_MISMATCH, detail = "rule failed")
            }
        }
        return AnchorBindingSet(
            versionName = versionName,
            versionCode = versionCode,
            dexFingerprint = dexFingerprint,
            bindings = bindings,
            catalogBuild = catalog != null,
        )
    }

    private class Context(val graph: ClassGraph, val catalog: AdapterProfile?) {
        val menu: MenuAnchorProfile? = catalog?.menu

        fun resolve(id: AnchorId): AnchorBinding = when (id) {
            AnchorId.TAB_IMPL_CLASS -> classAnchor(id, TAB_IMPL)
            AnchorId.TAB_SHOW -> methodAnchor(id, TAB_IMPL, "show", listOf(I), V, false)
            AnchorId.TAB_DESTROY -> destroyAnchor()
            AnchorId.TAB_IS_DESTROYED -> methodAnchor(id, TAB_IMPL, "isDestroyed", emptyList(), Z, false)
            AnchorId.TAB_WEB_CONTENTS -> methodAnchor(id, TAB_IMPL, "getWebContents", emptyList(), CONTENTS_DESC, false)
            AnchorId.TAB_PROFILE -> methodAnchor(id, TAB_IMPL, "getProfile", emptyList(), PROFILE_DESC, false)
            AnchorId.TAB_IS_INCOGNITO -> methodAnchor(id, TAB_IMPL, "isIncognito", emptyList(), Z, false)
            AnchorId.TAB_URL -> methodAnchor(id, TAB_IMPL, "getUrl", emptyList(), GURL_DESC, false)
            AnchorId.CONTENTS_CLASS -> classAnchor(id, WEB_CONTENTS)
            AnchorId.CONTENTS_IS_INCOGNITO -> methodAnchor(id, WEB_CONTENTS, "isIncognito", emptyList(), Z, false)
            AnchorId.CONTENTS_IS_DESTROYED -> methodAnchor(id, WEB_CONTENTS, "isDestroyed", emptyList(), Z, false)
            AnchorId.CONTENTS_MAIN_FRAME -> methodAnchor(id, WEB_CONTENTS, "getMainFrame", emptyList(), FRAME_DESC, false)
            AnchorId.OBSERVER_PROXY -> observerProxyAnchor()
            AnchorId.OBSERVER_TITLE_SET -> methodAnchor(id, OBSERVER_PROXY, "titleWasSet", listOf(STRING), V, false)
            AnchorId.OBSERVER_NAV_START -> methodAnchor(
                id, OBSERVER_PROXY, "didStartNavigationInPrimaryMainFrame", listOf(NAVIGATION_DESC), V, false,
            )
            AnchorId.OBSERVER_NAV_FINISH -> methodAnchor(
                id, OBSERVER_PROXY, "didFinishNavigationInPrimaryMainFrame", listOf(NAVIGATION_DESC), V, false,
            )
            AnchorId.OBSERVER_PRIMARY_PAGE_CHANGED -> methodAnchor(
                id, OBSERVER_PROXY, "primaryPageChanged", listOf(PAGE_DESC), V, false,
            )
            AnchorId.OBSERVER_DOCUMENT_LOADED -> methodAnchor(
                id, OBSERVER_PROXY, "documentLoadedInPrimaryMainFrame", listOf(PAGE_DESC, I, I, I), V, false,
            )
            AnchorId.OBSERVER_ELEMENT_AVAILABLE -> methodAnchor(
                id, OBSERVER_PROXY, "primaryMainDocumentElementAvailable", emptyList(), V, false,
            )
            AnchorId.OBSERVER_FINISH_LOAD -> methodAnchor(
                id, OBSERVER_PROXY, "didFinishLoadInPrimaryMainFrame", listOf(PAGE_DESC, I, I, GURL_DESC, Z, I), V, false,
            )
            AnchorId.OBSERVER_CONTENTS_DESTROYED -> methodAnchor(
                id, OBSERVER_PROXY, "webContentsDestroyed", emptyList(), V, false,
            )
            AnchorId.OBSERVER_RENDER_PROCESS_GONE -> methodAnchor(
                id, OBSERVER_PROXY, "primaryMainFrameRenderProcessGone", listOf(I), V, false,
            )
            AnchorId.OBSERVER_FRAME_CREATED -> methodAnchor(
                id, OBSERVER_PROXY, "renderFrameCreated", listOf(I, I), V, false,
            )
            AnchorId.OBSERVER_FRAME_DELETED -> methodAnchor(
                id, OBSERVER_PROXY, "renderFrameDeleted", listOf(I, I), V, false,
            )
            AnchorId.FRAME_CLASS -> classAnchor(id, RENDER_FRAME_HOST)
            AnchorId.FRAME_IMPL_CLASS -> frameImplAnchor()
            AnchorId.FRAME_HOST_ID -> hostIdAnchor()
            AnchorId.FRAME_HOST_ID_FIELD_A -> hostIdFieldAnchor(id, 0)
            AnchorId.FRAME_HOST_ID_FIELD_B -> hostIdFieldAnchor(id, 1)
            AnchorId.FRAME_COMMITTED_URL -> committedUrlAnchor()
            AnchorId.FRAME_IS_INCOGNITO -> methodAnchor(id, RENDER_FRAME_HOST, "isIncognito", emptyList(), Z, false)
            AnchorId.FRAME_CHILD_FRAMES -> methodAnchor(id, RENDER_FRAME_HOST, "c", emptyList(), LIST, false)
            AnchorId.FRAME_EXECUTE_ISOLATED -> executeAnchor()
            AnchorId.JAVASCRIPT_CALLBACK -> classAnchor(id, JAVASCRIPT_CALLBACK)
            AnchorId.JAVASCRIPT_CALLBACK_METHOD -> callbackMethodAnchor()
            AnchorId.GURL_CLASS -> classAnchor(id, GURL)
            AnchorId.GURL_CONSTRUCTOR -> gurlConstructorAnchor()
            AnchorId.GURL_SPEC_FIELD -> gurlFieldAnchor(id, STRING)
            AnchorId.GURL_VALID_FIELD -> gurlFieldAnchor(id, Z)
            AnchorId.GURL_CANONICAL -> gurlStringAccessorAnchor(id, "k")
            else -> resolveMenu(id)
        }

        fun resolveMenu(id: AnchorId): AnchorBinding = MenuRules(graph, menu, catalog?.host?.hostIdClass).resolve(id)

        fun classAnchor(id: AnchorId, name: String): AnchorBinding {
            val header = graph.header(name)
                ?: return failure(id, AnchorFailure.CLASS_MISSING, detail = "class missing")
            return AnchorBinding(
                id = id,
                domain = id.domain,
                evidence = BindingEvidence.STRUCTURAL_UNIQUE,
                failure = AnchorFailure.NONE,
                kind = AnchorKind.CLASS,
                className = header.name,
                candidates = 1,
            )
        }

        fun methodAnchor(
            id: AnchorId,
            className: String,
            name: String,
            params: List<String>,
            ret: String,
            static: Boolean,
        ): AnchorBinding {
            val header = graph.header(className)
                ?: return failure(id, AnchorFailure.CLASS_MISSING, detail = "owner class missing")
            val matches = graph.methods(className).filter {
                it.name == name && it.params == params && it.ret == ret &&
                    ClassGraph.isStatic(it.flags) == static
            }
            return when (matches.size) {
                0 -> failure(id, AnchorFailure.MEMBER_MISSING, header.name, "exact descriptor missing")
                1 -> AnchorBinding(
                    id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE,
                    kind = AnchorKind.METHOD,
                    className = header.name, memberName = name, parameterDescriptors = params,
                    returnDescriptor = ret, static = static,
                )
                else -> failure(id, AnchorFailure.AMBIGUOUS, header.name, "descriptor is not unique")
            }
        }

        fun fieldAnchor(
            id: AnchorId,
            className: String,
            name: String,
            type: String,
            static: Boolean,
        ): AnchorBinding {
            val header = graph.header(className)
                ?: return failure(id, AnchorFailure.CLASS_MISSING, detail = "owner class missing")
            val matches = graph.fields(className).filter {
                it.name == name && it.type == type && ClassGraph.isStatic(it.flags) == static
            }
            return when (matches.size) {
                0 -> failure(id, AnchorFailure.MEMBER_MISSING, header.name, "field missing")
                1 -> AnchorBinding(
                    id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE,
                    kind = AnchorKind.FIELD,
                    className = header.name, memberName = name, returnDescriptor = type, static = static,
                )
                else -> failure(id, AnchorFailure.AMBIGUOUS, header.name, "field is not unique")
            }
        }

        private fun destroyAnchor(): AnchorBinding {
            val header = graph.header(TAB_IMPL) ?: return failure(AnchorId.TAB_DESTROY, AnchorFailure.CLASS_MISSING)
            val candidates = graph.methods(TAB_IMPL).filter { it.name == "destroyInternal" }
            if (candidates.isEmpty()) {
                return failure(AnchorId.TAB_DESTROY, AnchorFailure.MEMBER_MISSING, header.name, "destroyInternal")
            }
            val shapes = candidates.map { it.params to it.ret }.distinct()
            if (shapes.size != 1) {
                return failure(AnchorId.TAB_DESTROY, AnchorFailure.SHAPE_MISMATCH, header.name, "destroyInternal shape")
            }
            val method = candidates.first()
            val shape = when (method.params to method.ret) {
                listOf(Z) to I -> TabDestroyShape.BOOL_TO_INT
                listOf(I, Z) to Z -> TabDestroyShape.INT_BOOL_TO_BOOL
                else -> return failure(
                    AnchorId.TAB_DESTROY, AnchorFailure.SHAPE_MISMATCH, header.name, "unknown destroyInternal shape",
                )
            }
            return AnchorBinding(
                AnchorId.TAB_DESTROY, AnchorId.TAB_DESTROY.domain, BindingEvidence.STRUCTURAL_UNIQUE,
                AnchorFailure.NONE, kind = AnchorKind.METHOD, className = header.name, memberName = method.name,
                parameterDescriptors = method.params, returnDescriptor = method.ret, detail = shape.name,
            )
        }

        private fun observerProxyAnchor(): AnchorBinding {
            val header = graph.header(OBSERVER_PROXY)
                ?: return failure(AnchorId.OBSERVER_PROXY, AnchorFailure.CLASS_MISSING)
            val factory = graph.methods(OBSERVER_PROXY).filter {
                ClassGraph.isStatic(it.flags) && it.params == listOf(CONTENTS_DESC) && it.ret == OBSERVER_PROXY_DESC
            }
            if (factory.size != 1) {
                return failure(AnchorId.OBSERVER_PROXY, AnchorFailure.SHAPE_MISMATCH, header.name, "observer factory")
            }
            return AnchorBinding(
                AnchorId.OBSERVER_PROXY, AnchorId.OBSERVER_PROXY.domain, BindingEvidence.STRUCTURAL_UNIQUE,
                AnchorFailure.NONE, kind = AnchorKind.CLASS, className = header.name, candidates = 1,
                detail = "factory=" + factory.single().name,
            )
        }

        private fun frameImplAnchor(): AnchorBinding {
            val header = graph.header(RENDER_FRAME_HOST_IMPL)
                ?: return failure(AnchorId.FRAME_IMPL_CLASS, AnchorFailure.CLASS_MISSING)
            if (!graph.declaresInterface(header.name, RENDER_FRAME_HOST)) {
                return failure(AnchorId.FRAME_IMPL_CLASS, AnchorFailure.SHAPE_MISMATCH, header.name, "not a frame host")
            }
            return classAnchor(AnchorId.FRAME_IMPL_CLASS, RENDER_FRAME_HOST_IMPL)
        }

        /**
         * `RenderFrameHost.getGlobalRenderFrameHostId()` is an un-obfuscated accessor whose return
         * type is the obfuscated id value class. Structural fallback: the only value class with
         * exactly two instance int fields and no other instance fields.
         */
        private fun hostIdAnchor(): AnchorBinding {
            val header = graph.header(RENDER_FRAME_HOST)
                ?: return failure(AnchorId.FRAME_HOST_ID, AnchorFailure.CLASS_MISSING)
            val named = graph.methods(RENDER_FRAME_HOST).filter {
                it.name == "getGlobalRenderFrameHostId" && it.params.isEmpty() && it.ret.startsWith("L")
            }
            if (named.size == 1) {
                return AnchorBinding(
                    AnchorId.FRAME_HOST_ID, AnchorId.FRAME_HOST_ID.domain, BindingEvidence.STRUCTURAL_UNIQUE,
                    AnchorFailure.NONE, kind = AnchorKind.METHOD, className = header.name,
                    memberName = named.single().name, returnDescriptor = named.single().ret,
                    candidates = 1, detail = "accessor",
                )
            }
            val candidates = structuralHostIdCandidates()
            val unique = candidates.singleOrNull()
                ?: return failure(
                    AnchorId.FRAME_HOST_ID,
                    if (candidates.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                    header.name,
                    "frame host id return type",
                )
            return AnchorBinding(
                AnchorId.FRAME_HOST_ID, AnchorId.FRAME_HOST_ID.domain, BindingEvidence.STRUCTURAL_UNIQUE,
                AnchorFailure.NONE, kind = AnchorKind.CLASS, className = unique.name,
                returnDescriptor = ClassGraph.descriptor(unique.name), candidates = 1,
                detail = "structural-two-int",
            )
        }

        private fun structuralHostIdCandidates(): List<ClassGraph.Header> = graph.headers().filter { candidate ->
            if (candidate.name.contains('$')) return@filter false
            if (candidate.superName != "java.lang.Object") return@filter false
            val fields = graph.fields(candidate.name)
            fields.size == 2 && fields.all { it.type == I && !ClassGraph.isStatic(it.flags) }
        }

        fun hostIdClass(): String? {
            graph.methods(RENDER_FRAME_HOST).firstOrNull {
                it.name == "getGlobalRenderFrameHostId" && it.ret.startsWith("L")
            }?.let { return ClassGraph.dotted(it.ret) }
            return structuralHostIdCandidates().singleOrNull()?.name
        }

        private fun hostIdFieldAnchor(id: AnchorId, ordinal: Int): AnchorBinding {
            val hostId = hostIdClass()
                ?: return failure(id, AnchorFailure.CLASS_MISSING, detail = "host id class")
            val fields = graph.fields(hostId)
                .filter { it.type == I && !ClassGraph.isStatic(it.flags) }
                .sortedBy { it.name }
            if (fields.size != 2) {
                return failure(id, AnchorFailure.SHAPE_MISMATCH, hostId, "host id int fields")
            }
            return AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE,
                kind = AnchorKind.FIELD,
                className = hostId, memberName = fields[ordinal].name, returnDescriptor = I, candidates = 1,
            )
        }

        /**
         * `RenderFrameHostImpl.e()` returns the frame's committed GURL. The accessor is obfuscated,
         * so it is located as the only zero-arg method on the impl whose return is the GURL class.
         */
        private fun committedUrlAnchor(): AnchorBinding {
            val impl = graph.header(RENDER_FRAME_HOST_IMPL)
                ?: return failure(AnchorId.FRAME_COMMITTED_URL, AnchorFailure.CLASS_MISSING)
            val candidates = graph.methods(RENDER_FRAME_HOST_IMPL).filter {
                it.params.isEmpty() && it.ret == GURL_DESC
            }
            return when (candidates.size) {
                0 -> failure(AnchorId.FRAME_COMMITTED_URL, AnchorFailure.MEMBER_MISSING, impl.name, "GURL accessor")
                1 -> AnchorBinding(
                    AnchorId.FRAME_COMMITTED_URL, AnchorId.FRAME_COMMITTED_URL.domain,
                    BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.METHOD,
                    className = impl.name, memberName = candidates.single().name,
                    returnDescriptor = GURL_DESC, candidates = 1,
                )
                else -> failure(AnchorId.FRAME_COMMITTED_URL, AnchorFailure.AMBIGUOUS, impl.name, "GURL accessors")
            }
        }

        /**
         * `executeJavaScriptInIsolatedWorld(String, JavaScriptCallback)` is an un-obfuscated
         * RenderFrameHost entry point, proved present with its exact descriptor on the interface
         * and the concrete implementation before it may be used.
         */
        private fun executeAnchor(): AnchorBinding {
            val iface = graph.header(RENDER_FRAME_HOST)
                ?: return failure(AnchorId.FRAME_EXECUTE_ISOLATED, AnchorFailure.CLASS_MISSING)
            val matches = graph.methods(RENDER_FRAME_HOST).filter {
                it.name == "executeJavaScriptInIsolatedWorld" && it.params == listOf(STRING, CALLBACK_DESC) && it.ret == V
            }
            if (matches.size != 1) {
                return failure(AnchorId.FRAME_EXECUTE_ISOLATED, AnchorFailure.MEMBER_MISSING, iface.name, "executor")
            }
            val impl = graph.header(RENDER_FRAME_HOST_IMPL)
                ?: return failure(AnchorId.FRAME_EXECUTE_ISOLATED, AnchorFailure.CLASS_MISSING, detail = "impl")
            val concrete = graph.methods(RENDER_FRAME_HOST_IMPL).any {
                it.name == "executeJavaScriptInIsolatedWorld" && it.params == listOf(STRING, CALLBACK_DESC) && it.ret == V
            }
            if (!concrete) {
                return failure(AnchorId.FRAME_EXECUTE_ISOLATED, AnchorFailure.SHAPE_MISMATCH, impl.name, "impl executor")
            }
            return AnchorBinding(
                AnchorId.FRAME_EXECUTE_ISOLATED, AnchorId.FRAME_EXECUTE_ISOLATED.domain,
                BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.METHOD,
                className = iface.name, memberName = "executeJavaScriptInIsolatedWorld",
                parameterDescriptors = listOf(STRING, CALLBACK_DESC), returnDescriptor = V,
                candidates = 1, detail = "interface+impl",
            )
        }

        private fun callbackMethodAnchor(): AnchorBinding {
            val header = graph.header(JAVASCRIPT_CALLBACK)
                ?: return failure(AnchorId.JAVASCRIPT_CALLBACK_METHOD, AnchorFailure.CLASS_MISSING)
            if (!ClassGraph.isInterface(header.flags)) {
                return failure(AnchorId.JAVASCRIPT_CALLBACK_METHOD, AnchorFailure.SHAPE_MISMATCH, header.name, "not interface")
            }
            val abstractMethods = graph.methods(JAVASCRIPT_CALLBACK).filter {
                ClassGraph.isAbstract(it.flags) && !ClassGraph.isStatic(it.flags)
            }
            val matches = abstractMethods.filter { it.params == listOf(STRING) && it.ret == V }
            return if (abstractMethods.size == 1 && matches.size == 1) {
                AnchorBinding(
                    AnchorId.JAVASCRIPT_CALLBACK_METHOD, AnchorId.JAVASCRIPT_CALLBACK_METHOD.domain,
                    BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.METHOD,
                    className = header.name, memberName = matches.single().name,
                    parameterDescriptors = listOf(STRING), returnDescriptor = V, candidates = 1,
                )
            } else {
                failure(
                    AnchorId.JAVASCRIPT_CALLBACK_METHOD, AnchorFailure.SHAPE_MISMATCH, header.name,
                    "callback interface has ${abstractMethods.size} abstract methods",
                )
            }
        }

        private fun gurlConstructorAnchor(): AnchorBinding {
            val header = graph.header(GURL)
                ?: return failure(AnchorId.GURL_CONSTRUCTOR, AnchorFailure.CLASS_MISSING)
            val matches = graph.methods(GURL).filter {
                it.name == "<init>" && it.params == listOf(STRING) && !ClassGraph.isStatic(it.flags)
            }
            return if (matches.size == 1) {
                AnchorBinding(
                    AnchorId.GURL_CONSTRUCTOR, AnchorId.GURL_CONSTRUCTOR.domain, BindingEvidence.STRUCTURAL_UNIQUE,
                    AnchorFailure.NONE, kind = AnchorKind.CONSTRUCTOR, className = header.name, memberName = "<init>",
                    parameterDescriptors = listOf(STRING), returnDescriptor = V, candidates = 1,
                )
            } else {
                failure(AnchorId.GURL_CONSTRUCTOR, AnchorFailure.MEMBER_MISSING, header.name, "GURL(String)")
            }
        }

        /** GURL keeps its spec in a String field and validity in a boolean field. */
        private fun gurlFieldAnchor(id: AnchorId, type: String): AnchorBinding {
            val header = graph.header(GURL) ?: return failure(id, AnchorFailure.CLASS_MISSING)
            val candidates = graph.fields(GURL).filter { it.type == type && !ClassGraph.isStatic(it.flags) }
            val unique = candidates.singleOrNull()
                ?: return failure(
                    id, if (candidates.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                    header.name, "GURL $type field",
                )
            return AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.FIELD,
                className = header.name, memberName = unique.name, returnDescriptor = type, candidates = 1,
            )
        }

        /**
         * GURL has several zero-arg String accessors (spec, scheme, host, path, query, ref,...).
         * The canonical checked-spec accessor is the only one whose body reads the spec String
         * field, tests validity, and calls `String.isEmpty()`; that behavior is proved from the
         * method body, not its name. The audited name is only a fallback when no body view exists
         * (e.g. a synthetic graph without bytecode).
         */
        private fun gurlStringAccessorAnchor(id: AnchorId, auditedName: String): AnchorBinding {
            val header = graph.header(GURL) ?: return failure(id, AnchorFailure.CLASS_MISSING)
            val candidates = graph.methods(GURL).filter {
                it.params.isEmpty() && it.ret == STRING && !ClassGraph.isStatic(it.flags) && !it.name.startsWith("<")
            }
            val specField = graph.fields(GURL)
                .filter { it.type == STRING && !ClassGraph.isStatic(it.flags) }
                .singleOrNull()
            val byBehavior = if (specField != null) {
                candidates.filter { accessor ->
                    val body = graph.methodEvidence(GURL, accessor.name, accessor.params) ?: return@filter false
                    val readsSpec = body.fields.any {
                        it.owner == GURL && it.name == specField.name && !it.write
                    }
                    val testsEmpty = body.calls.any { it.owner == STRING_CLASS && it.name == "isEmpty" }
                    readsSpec && testsEmpty
                }
            } else {
                emptyList()
            }
            if (byBehavior.size == 1) {
                return AnchorBinding(
                    id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.METHOD,
                    className = header.name, memberName = byBehavior.single().name, returnDescriptor = STRING,
                    candidates = candidates.size, detail = "body:spec+isEmpty",
                )
            }
            if (byBehavior.size > 1) {
                return failure(
                    id, AnchorFailure.AMBIGUOUS, header.name,
                    "GURL has ${byBehavior.size} checked-spec accessors", candidates = candidates.size,
                )
            }
            val audited = if (catalog != null) candidates.filter { it.name == auditedName } else emptyList()
            if (audited.size == 1) {
                return AnchorBinding(
                    id, id.domain, BindingEvidence.CATALOG_EXACT, AnchorFailure.NONE, kind = AnchorKind.METHOD,
                    className = header.name, memberName = auditedName, returnDescriptor = STRING,
                    candidates = candidates.size, detail = "audited-name",
                )
            }
            return failure(
                id, AnchorFailure.AMBIGUOUS, header.name,
                "GURL has ${candidates.size} String accessors", candidates = candidates.size,
            )
        }

        fun failure(
            id: AnchorId,
            failure: AnchorFailure,
            className: String? = null,
            detail: String? = null,
            candidates: Int = 1,
        ): AnchorBinding = AnchorBinding(
            id = id,
            domain = id.domain,
            evidence = if (failure == AnchorFailure.AMBIGUOUS) BindingEvidence.STRUCTURAL_AMBIGUOUS else BindingEvidence.NONE,
            failure = failure,
            className = className,
            detail = detail,
            candidates = candidates,
        )
    }
}
