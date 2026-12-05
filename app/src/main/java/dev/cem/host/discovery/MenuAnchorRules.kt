package dev.cem.host.discovery

/**
 * Structural discovery of the Chrome app-menu anchors.
 *
 * The audited builds were described by an offline DEX audit ([chrome_adapter.py]); these rules
 * reproduce that audit from stable structure so a Chrome update can be supported without a new
 * hand-written table:
 *
 *  1. `ChromeTabbedActivity` has the only non-static public four-argument menu action
 *     `(int, boolean, Bundle, <param>) : boolean`.
 *  2. The activity has exactly one zero-argument, non-synthetic method returning an abstract
 *     class whose instances hold one `Context` field and one `ActivityTabProvider` field — the
 *     menu delegate.
 *  3. The delegate declares exactly one abstract zero-argument method returning a concrete list
 *     type that provides `size():int`, `get(int):Object`, `add(int,Object):void` — the menu model
 *     list.
 *  4. The delegate has exactly one non-context/provider field whose type is accepted by a static
 *     `(Theme, int, boolean) : Builder` helper — the theme; that helper is the item builder entry.
 *  5. The builder has a zero-argument accessor returning `PropertyModel`; the helper has a static
 *     `(PropertyModel, boolean) : Item` factory; the item has an int and a model field.
 *  6. The builder constructor takes an array of a key-holder type; exactly one abstract class with
 *     only `public static` fields of subclasses of that key base (and no methods) holds the keys.
 *  7. `PropertyModel` has one `Map` field and a `(Key, Object) : void` setter.
 *
 * When the catalog supplies the audited name for an anchor, a structural candidate with that name
 * wins; the catalog is a tie-breaker for genuinely ambiguous shapes (several key-set classes),
 * never the sole evidence for a hook.
 */
internal class MenuRules(
    private val graph: ClassGraph,
    private val catalog: MenuAnchorProfile?,
    private val hostIdClass: String? = null,
) {
    private val base = AnchorResolver

    private companion object {
        /** Stable Chromium menu key constants written by the key-holder's `<clinit>`. */
        const val MENU_KEY_ID = "MENU_ITEM_ID"
        const val MENU_KEY_TITLE = "TITLE"
        const val MENU_KEY_ICON = "ICON"
    }

    fun resolve(id: AnchorId): AnchorBinding = when (id) {
        AnchorId.MENU_ACTIVITY -> resolveActivity()
        AnchorId.MENU_ACTION, AnchorId.MENU_ACTION_PARAM -> resolveAction(id)
        AnchorId.MENU_DELEGATE_CREATE, AnchorId.MENU_DELEGATE_BASE -> resolveDelegateCreate(id)
        AnchorId.MENU_BUILD_LIST, AnchorId.MENU_MODEL_LIST -> resolveBuildList(id)
        AnchorId.MENU_LIST_SIZE, AnchorId.MENU_LIST_GET, AnchorId.MENU_LIST_ADD -> resolveListMethod(id)
        AnchorId.MENU_THEME, AnchorId.MENU_THEME_FIELD -> resolveTheme(id)
        AnchorId.MENU_HELPER, AnchorId.MENU_BUILD_BASE, AnchorId.MENU_BUILD_BASE_RETURN,
        AnchorId.MENU_BUILD_MODEL, AnchorId.MENU_ITEM_FACTORY, AnchorId.MENU_ITEM_CLASS,
        AnchorId.MENU_ITEM_TYPE_FIELD, AnchorId.MENU_ITEM_MODEL_FIELD -> resolveItemShape(id)
        AnchorId.MENU_KEY_SET, AnchorId.MENU_ID_KEY, AnchorId.MENU_TITLE_KEY, AnchorId.MENU_ICON_KEY ->
            resolveKeySet(id)
        AnchorId.MENU_SET_OBJECT, AnchorId.MENU_MODEL_DATA_FIELD -> resolvePropertyModel(id)
        AnchorId.MENU_PROVIDER -> classBinding(id, AnchorResolver.ACTIVITY_TAB_PROVIDER)
        AnchorId.MENU_PROVIDER_FIELD -> resolveProviderField()
        AnchorId.MENU_PROVIDER_GET -> resolveProviderGet()
        AnchorId.MENU_CONTEXT_FIELD -> resolveContextField()
        AnchorId.MENU_TAB_IS_INCOGNITO -> resolveTabIsIncognito()
        AnchorId.MENU_TAB_URL -> resolveTabUrl()
        else -> failure(id, AnchorFailure.UNSUPPORTED, detail = "not a menu anchor")
    }

    private fun failure(
        id: AnchorId,
        failure: AnchorFailure,
        className: String? = null,
        detail: String? = null,
    ): AnchorBinding = AnchorBinding(
        id = id,
        domain = id.domain,
        evidence = if (failure == AnchorFailure.AMBIGUOUS) BindingEvidence.STRUCTURAL_AMBIGUOUS else BindingEvidence.NONE,
        failure = failure,
        className = className,
        detail = detail,
    )

    private fun classBinding(id: AnchorId, name: String): AnchorBinding {
        val header = graph.header(name) ?: return failure(id, AnchorFailure.CLASS_MISSING, detail = "class missing")
        return AnchorBinding(
            id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE,
            kind = AnchorKind.CLASS, className = header.name,
        )
    }

    private fun methodBinding(
        id: AnchorId,
        className: String,
        name: String,
        params: List<String>,
        ret: String,
        static: Boolean = false,
    ): AnchorBinding = AnchorBinding(
        id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE,
        kind = AnchorKind.METHOD, className = className, memberName = name,
        parameterDescriptors = params, returnDescriptor = ret, static = static,
    )

    private fun fieldBinding(
        id: AnchorId,
        className: String,
        name: String,
        type: String,
        static: Boolean = false,
    ): AnchorBinding = AnchorBinding(
        id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE,
        kind = AnchorKind.FIELD, className = className, memberName = name,
        returnDescriptor = type, static = static,
    )

    private fun resolveActivity(): AnchorBinding = classBinding(AnchorId.MENU_ACTIVITY, AnchorResolver.ACTIVITY)

    private fun actionShape(): List<ClassGraph.Method> =
        graph.methods(AnchorResolver.ACTIVITY).filter { method ->
            !ClassGraph.isStatic(method.flags) &&
                ClassGraph.isPublic(method.flags) &&
                !ClassGraph.isSynthetic(method.flags) &&
                method.params.size == 4 &&
                method.params[0] == AnchorResolver.I &&
                method.params[1] == AnchorResolver.Z &&
                method.params[2] == AnchorResolver.BUNDLE &&
                method.params[3].startsWith("L") &&
                method.ret == AnchorResolver.Z
        }

    private fun resolveAction(id: AnchorId): AnchorBinding {
        val action = actionShape()
        if (action.size != 1) {
            return failure(
                id,
                if (action.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                AnchorResolver.ACTIVITY,
                "menu action shape",
            )
        }
        val method = action.single()
        return if (id == AnchorId.MENU_ACTION_PARAM) {
            AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = ClassGraph.dotted(method.params[3]), candidates = 1,
            )
        } else {
            methodBinding(
                id, AnchorResolver.ACTIVITY, method.name, method.params, method.ret,
            )
        }
    }

    /** Delegate candidate: abstract class with one Context field and one tab-provider field. */
    private fun delegateCandidates(): List<Pair<ClassGraph.Method, ClassGraph.Header>> {
        val result = ArrayList<Pair<ClassGraph.Method, ClassGraph.Header>>()
        val activity = graph.header(AnchorResolver.ACTIVITY) ?: return result
        for (method in graph.methods(AnchorResolver.ACTIVITY)) {
            if (ClassGraph.isStatic(method.flags) || ClassGraph.isSynthetic(method.flags)) continue
            if (method.params.isNotEmpty() || !method.ret.startsWith("L")) continue
            val delegate = graph.header(ClassGraph.dotted(method.ret)) ?: continue
            if (!ClassGraph.isAbstract(delegate.flags) || ClassGraph.isInterface(delegate.flags)) continue
            val contextFields = graph.fields(delegate.name).filter {
                it.type == AnchorResolver.CONTEXT && !ClassGraph.isStatic(it.flags)
            }
            val providerFields = graph.fields(delegate.name).filter {
                it.type == AnchorResolver.PROVIDER_DESC && !ClassGraph.isStatic(it.flags)
            }
            if (contextFields.size != 1 || providerFields.size != 1) continue
            if (listMethodOf(delegate.name) == null) continue
            if (themeMatch(delegate.name) == null) continue
            result += method to delegate
        }
        return result
    }

    /** The delegate's single abstract no-arg method returning a list-shaped class. */
    private fun listMethodOf(delegate: String): ClassGraph.Method? {
        val candidates = graph.methods(delegate).filter { method ->
            !ClassGraph.isStatic(method.flags) &&
                ClassGraph.isAbstract(method.flags) &&
                method.params.isEmpty() &&
                method.ret.startsWith("L") &&
                listShape(ClassGraph.dotted(method.ret)) != null
        }
        return candidates.singleOrNull()
    }

    private data class ListShape(val size: ClassGraph.Method, val get: ClassGraph.Method, val add: ClassGraph.Method)

    private fun listShape(type: String): ListShape? {
        var size: ClassGraph.Method? = null
        var get: ClassGraph.Method? = null
        var add: ClassGraph.Method? = null
        for (entry in graph.hierarchy(type)) {
            for (method in graph.methods(entry.name)) {
                if (ClassGraph.isStatic(method.flags)) continue
                if (method.name == "size" && method.params.isEmpty() && method.ret == AnchorResolver.I) {
                    if (size == null) size = method
                } else if (method.name == "get" && method.params == listOf(AnchorResolver.I) &&
                    method.ret == AnchorResolver.OBJECT
                ) {
                    if (get == null) get = method
                } else if (method.name == "add" && method.params == listOf(AnchorResolver.I, AnchorResolver.OBJECT) &&
                    method.ret == AnchorResolver.V
                ) {
                    if (add == null) add = method
                }
            }
        }
        val result = ListShape(size ?: return null, get ?: return null, add ?: return null)
        return result
    }

    private fun listTypeOf(): String? {
        val delegate = delegate()?.second ?: return null
        return listMethodOf(delegate.name)?.ret?.let(ClassGraph::dotted)
    }

    private fun delegate(): Pair<ClassGraph.Method, ClassGraph.Header>? {
        val candidates = delegateCandidates()
        if (candidates.size == 1) return candidates.single()
        val audited = catalog?.delegateBase
        return candidates.firstOrNull { it.second.name == audited }
    }

    private fun resolveDelegateCreate(id: AnchorId): AnchorBinding {
        val delegate = delegate()
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, AnchorResolver.ACTIVITY, "delegate shape")
        return if (id == AnchorId.MENU_DELEGATE_BASE) {
            AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = delegate.second.name,
            )
        } else {
            methodBinding(
                id, AnchorResolver.ACTIVITY, delegate.first.name, delegate.first.params, delegate.first.ret,
            )
        }
    }

    private fun resolveBuildList(id: AnchorId): AnchorBinding {
        val delegate = delegate()
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, AnchorResolver.ACTIVITY, "delegate shape")
        val list = listMethodOf(delegate.second.name)
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, delegate.second.name, "list method")
        return if (id == AnchorId.MENU_MODEL_LIST) {
            AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = ClassGraph.dotted(list.ret),
            )
        } else {
            methodBinding(id, delegate.second.name, list.name, list.params, list.ret)
        }
    }

    private fun resolveListMethod(id: AnchorId): AnchorBinding {
        val type = listTypeOf()
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, detail = "list type")
        val shape = listShape(type) ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, type, "list shape")
        val method = when (id) {
            AnchorId.MENU_LIST_SIZE -> shape.size
            AnchorId.MENU_LIST_GET -> shape.get
            else -> shape.add
        }
        return methodBinding(id, type, method.name, method.params, method.ret)
    }

    /** Theme candidate: a delegate field accepted by a static `(Theme, int, boolean) : Builder`. */
    private data class ThemeMatch(
        val field: ClassGraph.Field,
        val helper: ClassGraph.Header,
        val buildBase: ClassGraph.Method,
    )

    private fun themeMatch(delegate: String): ThemeMatch? {
        val matches = ArrayList<ThemeMatch>()
        for (field in graph.fields(delegate)) {
            if (ClassGraph.isStatic(field.flags)) continue
            if (field.type == AnchorResolver.CONTEXT || field.type == AnchorResolver.PROVIDER_DESC) continue
            for (helper in builderHelpers(field.type)) {
                matches.add(ThemeMatch(field, helper.header, helper.method))
            }
        }
        if (matches.size == 1) return matches.single()
        val audited = catalog?.themeField
        val themeType = catalog?.theme
        return matches.firstOrNull { match ->
            (audited != null && match.field.name == audited) ||
                (themeType != null && ClassGraph.dotted(match.field.type) == themeType)
        }
    }

    private class BuilderHelper(val header: ClassGraph.Header, val method: ClassGraph.Method)

    /** Static `(someClass, int, boolean) : Builder` where Builder has a `() : PropertyModel` accessor. */
    private fun builderHelpers(theme: String): List<BuilderHelper> {
        val result = ArrayList<BuilderHelper>()
        val propertyModels = AnchorResolver.PROPERTY_MODEL_DESC
        for (header in graph.headers()) {
            // Scanning every class is bounded: Chrome has tens of thousands, and we exit early on
            // a method match; the method list is cached per class by the graph.
            if (ClassGraph.isInterface(header.flags)) continue
            for (method in graph.methods(header.name)) {
                if (!ClassGraph.isStatic(method.flags) || !ClassGraph.isPublic(method.flags)) continue
                if (method.params.size != 3) continue
                if (method.params[0] != theme) continue
                if (method.params[1] != AnchorResolver.I || method.params[2] != AnchorResolver.Z) continue
                if (!method.ret.startsWith("L")) continue
                val builderName = ClassGraph.dotted(method.ret)
                val builder = graph.header(builderName) ?: continue
                val buildModel = graph.methods(builderName).filter {
                    !ClassGraph.isStatic(it.flags) && it.params.isEmpty() && it.ret == propertyModels
                }
                if (buildModel.size != 1) continue
                val itemFactory = graph.methods(header.name).filter {
                    ClassGraph.isStatic(it.flags) &&
                        it.params == listOf(propertyModels, AnchorResolver.Z) &&
                        it.ret.startsWith("L") &&
                        itemHosts(it.ret)
                }
                if (itemFactory.isEmpty()) continue
                result += BuilderHelper(header, method)
            }
        }
        return result
    }

    private fun itemHosts(itemDescriptor: String): Boolean {
        val item = graph.header(ClassGraph.dotted(itemDescriptor)) ?: return false
        val fields = graph.fields(item.name)
        val hasInt = fields.any { it.type == AnchorResolver.I && !ClassGraph.isStatic(it.flags) }
        val hasModel = fields.any { it.type == AnchorResolver.PROPERTY_MODEL_DESC && !ClassGraph.isStatic(it.flags) }
        return hasInt && hasModel
    }

    private fun resolveTheme(id: AnchorId): AnchorBinding {
        val delegate = delegate() ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, detail = "delegate shape")
        val theme = themeMatch(delegate.second.name)
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, delegate.second.name, "theme shape")
        return if (id == AnchorId.MENU_THEME_FIELD) {
            fieldBinding(id, delegate.second.name, theme.field.name, theme.field.type)
        } else {
            AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = ClassGraph.dotted(theme.field.type),
            )
        }
    }

    /**
     * Item factories: static `(PropertyModel, boolean) : Item` helpers on the builder class, whose
     * item type holds an int and a PropertyModel field. Builds can carry several equally shaped
     * factories, so a relationship constraint decides: the menu delegate's own build methods call
     * the factory they use. That call edge is stable Chromium behavior and needs no obfuscated
     * name. More than one called candidate, or none, is refused.
     */
    private fun itemFactoryCandidates(helper: String): List<ClassGraph.Method> =
        graph.methods(helper).filter {
            ClassGraph.isStatic(it.flags) &&
                it.params == listOf(AnchorResolver.PROPERTY_MODEL_DESC, AnchorResolver.Z) &&
                it.ret.startsWith("L") &&
                itemHosts(it.ret)
        }

    private fun selectItemFactory(delegate: String, helper: String): ClassGraph.Method? {
        val candidates = itemFactoryCandidates(helper)
        if (candidates.size == 1) return candidates.single()
        if (candidates.isEmpty()) return null
        val byCallSite = candidates.filter { candidate ->
            graph.methods(delegate).any { method ->
                val body = graph.methodEvidence(delegate, method.name, method.params) ?: return@any false
                body.calls.any { it.owner == helper && it.name == candidate.name }
            }
        }
        return byCallSite.singleOrNull()
    }

    private fun builderClass(): String? {
        val delegate = delegate() ?: return null
        val theme = themeMatch(delegate.second.name) ?: return null
        return ClassGraph.dotted(theme.buildBase.ret)
    }

    private fun resolveItemShape(id: AnchorId): AnchorBinding {
        val delegate = delegate()
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, detail = "delegate shape")
        val theme = themeMatch(delegate.second.name)
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, detail = "theme shape")
        val helper = theme.helper
        val buildBase = theme.buildBase
        val builderName = ClassGraph.dotted(buildBase.ret)
        val buildModel = graph.methods(builderName).filter {
            !ClassGraph.isStatic(it.flags) && it.params.isEmpty() && it.ret == AnchorResolver.PROPERTY_MODEL_DESC
        }.singleOrNull()
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, builderName, "build model")
        val allFactories = itemFactoryCandidates(helper.name)
        val factoryMethod = selectItemFactory(delegate.second.name, helper.name)
        if (factoryMethod == null) {
            return failure(
                id, if (allFactories.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                helper.name, "item factory candidates=${allFactories.size}",
            )
        }
        val itemName = ClassGraph.dotted(factoryMethod.ret)
        val itemFields = graph.fields(itemName)
        val intField = itemFields.firstOrNull { it.type == AnchorResolver.I && !ClassGraph.isStatic(it.flags) }
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, itemName, "item int field")
        val modelField = itemFields.firstOrNull {
            it.type == AnchorResolver.PROPERTY_MODEL_DESC && !ClassGraph.isStatic(it.flags)
        } ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, itemName, "item model field")
        return when (id) {
            AnchorId.MENU_HELPER -> AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = helper.name,
            )
            AnchorId.MENU_BUILD_BASE -> methodBinding(
                id, helper.name, buildBase.name, buildBase.params, buildBase.ret,
            )
            AnchorId.MENU_BUILD_BASE_RETURN -> AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = builderName,
            )
            AnchorId.MENU_BUILD_MODEL -> methodBinding(
                id, builderName, buildModel.name, buildModel.params, buildModel.ret,
            )
            AnchorId.MENU_ITEM_FACTORY -> methodBinding(
                id, helper.name, factoryMethod.name, factoryMethod.params, factoryMethod.ret,
            )
            AnchorId.MENU_ITEM_CLASS -> AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = itemName,
            )
            AnchorId.MENU_ITEM_TYPE_FIELD -> fieldBinding(id, itemName, intField.name, intField.type)
            else -> fieldBinding(id, itemName, modelField.name, modelField.type)
        }
    }

    /** Key-holder candidates: abstract classes with only public static fields of one key base. */
    private fun keyBaseOfBuilder(): String? {
        val builderName = builderClass() ?: return null
        val constructors = graph.methods(builderName).filter { it.name == "<init>" }
        for (constructor in constructors) {
            if (constructor.params.size != 1 || !constructor.params[0].startsWith("[")) continue
            return constructor.params[0].substring(1)
        }
        return null
    }

    private data class KeySet(val name: String, val keys: Map<String, ClassGraph.Field>)

    /**
     * Structural candidate: only `<clinit>`, only public static fields, every field a key of the
     * builder's key base. Field names are obfuscated per build, so no name is required here; the
     * stable `MENU_ITEM_ID`/`TITLE`/`ICON` constants identify the specific keys afterwards.
     */
    private fun keySetCandidates(keyBase: String): List<KeySet> = graph.headers().mapNotNull { header ->
        if (!ClassGraph.isAbstract(header.flags) || ClassGraph.isInterface(header.flags)) return@mapNotNull null
        val fields = graph.fields(header.name)
        if (fields.size < 3 || fields.any { !ClassGraph.isStatic(it.flags) || !ClassGraph.isPublic(it.flags) }) {
            return@mapNotNull null
        }
        if (graph.methods(header.name).any { it.name != "<clinit>" }) return@mapNotNull null
        if (fields.any { field -> !subclassOfKey(field.type, keyBase) }) return@mapNotNull null
        KeySet(header.name, fields.associateBy { it.name })
    }

    /** A key field may be the key type itself, a subclass, or an array of either. */
    private fun subclassOfKey(type: String, keyBase: String): Boolean {
        val element = if (type.startsWith("[")) type.substring(1) else type
        if (element.length < 2 || element[0] != 'L' || element.last() != ';') return false
        val name = ClassGraph.dotted(element)
        if (name == ClassGraph.dotted(keyBase)) return true
        return graph.isSubclassOf(name, ClassGraph.dotted(keyBase))
    }

    /**
     * Key-set selection in precedence order:
     *  1. a single shape candidate — structural uniqueness;
     *  2. the only candidate whose `<clinit>` assigns the stable Chromium menu key constants
     *     (`MENU_ITEM_ID`, `TITLE`, `ICON`) to static key fields — class + constant semantics;
     *  3. the audited catalog name, as a tie-breaker only.
     * A build where (2) matches several candidates is refused rather than guessed.
     */
    private fun keySet(): KeySet? {
        val keyBase = keyBaseOfBuilder() ?: return null
        val candidates = keySetCandidates(keyBase)
        if (candidates.size == 1) return candidates.single()
        val byConstants = candidates.filter { hasMenuKeyConstants(it) }
        if (byConstants.size == 1) return byConstants.single()
        if (byConstants.size > 1) return null
        return catalog?.keySet?.let { audited -> candidates.firstOrNull { it.name == audited } }
    }

    private fun hasMenuKeyConstants(candidate: KeySet): Boolean {
        val constants = graph.staticFieldConstants(candidate.name)
        if (constants.isEmpty()) return false
        val values = constants.entries.associate { it.value to it.key }
        val idField = values[MENU_KEY_ID] ?: return false
        val titleField = values[MENU_KEY_TITLE] ?: return false
        val iconField = values[MENU_KEY_ICON] ?: return false
        return candidate.keys[idField] != null && candidate.keys[titleField] != null &&
            candidate.keys[iconField] != null
    }

    /** Field named by `MENU_ITEM_ID`, falling back to the catalog name, then the shape default. */
    private fun keyFieldName(selected: KeySet, constant: String, audited: String?, default: String): String {
        graph.staticFieldConstants(selected.name).entries.firstOrNull { it.value == constant }?.let {
            return it.key
        }
        if (audited != null && catalog != null && selected.name == catalog.keySet) return audited
        return default
    }

    private fun idKeyName(selected: KeySet): String =
        keyFieldName(selected, MENU_KEY_ID, catalog?.idKeyField, "a")

    private fun titleKeyName(selected: KeySet): String =
        keyFieldName(selected, MENU_KEY_TITLE, catalog?.titleKeyField, "b")

    private fun iconKeyName(selected: KeySet): String =
        keyFieldName(selected, MENU_KEY_ICON, catalog?.iconKeyField, "l")

    private fun resolveKeySet(id: AnchorId): AnchorBinding {
        val keyBase = keyBaseOfBuilder()
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, builderClass(), "builder key base")
        val candidates = keySetCandidates(keyBase)
        val selected = keySet()
            ?: return failure(
                id,
                if (candidates.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                builderClass(), "key set candidates=${candidates.size}",
            )
        val keyName = when (id) {
            AnchorId.MENU_ID_KEY -> idKeyName(selected)
            AnchorId.MENU_TITLE_KEY -> titleKeyName(selected)
            AnchorId.MENU_ICON_KEY -> iconKeyName(selected)
            else -> null
        }
        if (id == AnchorId.MENU_KEY_SET) {
            return AnchorBinding(
                id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.CLASS,
                className = selected.name, candidates = candidates.size,
            )
        }
        val field = keyName?.let(selected.keys::get)
            ?: return failure(id, AnchorFailure.MEMBER_MISSING, selected.name, "key field")
        return AnchorBinding(
            id, id.domain, BindingEvidence.STRUCTURAL_UNIQUE, AnchorFailure.NONE, kind = AnchorKind.FIELD,
            className = selected.name, memberName = field.name, returnDescriptor = field.type,
            static = true, candidates = candidates.size,
        )
    }

    private fun resolvePropertyModel(id: AnchorId): AnchorBinding {
        val header = graph.header(AnchorResolver.PROPERTY_MODEL)
            ?: return failure(id, AnchorFailure.CLASS_MISSING)
        val maps = graph.fields(AnchorResolver.PROPERTY_MODEL).filter {
            it.type == AnchorResolver.MAP && !ClassGraph.isStatic(it.flags)
        }
        if (maps.size != 1) {
            return failure(id, AnchorFailure.SHAPE_MISMATCH, header.name, "property model map fields=${maps.size}")
        }
        if (id == AnchorId.MENU_MODEL_DATA_FIELD) {
            return fieldBinding(id, header.name, maps.single().name, maps.single().type)
        }
        val keySet = keySet() ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, header.name, "key set")
        val titleKey = keySet.keys[titleKeyName(keySet)]
            ?: return failure(id, AnchorFailure.SHAPE_MISMATCH, keySet.name, "title key")
        val setters = graph.methods(AnchorResolver.PROPERTY_MODEL).filter {
            !ClassGraph.isStatic(it.flags) &&
                it.params == listOf(titleKey.type, AnchorResolver.OBJECT) &&
                it.ret == AnchorResolver.V
        }
        return if (setters.size == 1) {
            methodBinding(id, header.name, setters.single().name, setters.single().params, setters.single().ret)
        } else {
            failure(
                id, if (setters.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                header.name, "property setter",
            )
        }
    }

    private fun delegateClass(): String? = delegate()?.second?.name

    private fun resolveProviderField(): AnchorBinding {
        val name = delegateClass() ?: return failure(AnchorId.MENU_PROVIDER_FIELD, AnchorFailure.SHAPE_MISMATCH)
        val fields = graph.fields(name).filter {
            it.type == AnchorResolver.PROVIDER_DESC && !ClassGraph.isStatic(it.flags)
        }
        val field = fields.singleOrNull()
            ?: return failure(AnchorId.MENU_PROVIDER_FIELD, AnchorFailure.SHAPE_MISMATCH, name, "provider field")
        return fieldBinding(AnchorId.MENU_PROVIDER_FIELD, name, field.name, field.type)
    }

    private fun resolveProviderGet(): AnchorBinding {
        val provider = graph.header(AnchorResolver.ACTIVITY_TAB_PROVIDER)
            ?: return failure(AnchorId.MENU_PROVIDER_GET, AnchorFailure.CLASS_MISSING)
        val candidates = graph.methods(AnchorResolver.ACTIVITY_TAB_PROVIDER).filter {
            it.params.isEmpty() && it.ret == AnchorResolver.TAB_DESC &&
                !ClassGraph.isStatic(it.flags) && !ClassGraph.isAbstract(it.flags)
        }
        val method = candidates.singleOrNull()
            ?: return failure(
                AnchorId.MENU_PROVIDER_GET,
                if (candidates.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                provider.name, "provider accessor",
            )
        return methodBinding(AnchorId.MENU_PROVIDER_GET, provider.name, method.name, method.params, method.ret)
    }

    private fun resolveContextField(): AnchorBinding {
        val name = delegateClass() ?: return failure(AnchorId.MENU_CONTEXT_FIELD, AnchorFailure.SHAPE_MISMATCH)
        val fields = graph.fields(name).filter {
            it.type == AnchorResolver.CONTEXT && !ClassGraph.isStatic(it.flags)
        }
        val field = fields.singleOrNull()
            ?: return failure(AnchorId.MENU_CONTEXT_FIELD, AnchorFailure.SHAPE_MISMATCH, name, "context field")
        return fieldBinding(AnchorId.MENU_CONTEXT_FIELD, name, field.name, field.type)
    }

    private fun resolveTabIsIncognito(): AnchorBinding {
        val candidates = graph.methods(AnchorResolver.TAB).filter {
            it.name == "isIncognito" && it.params.isEmpty() && it.ret == AnchorResolver.Z &&
                !ClassGraph.isStatic(it.flags)
        }
        val method = candidates.singleOrNull()
            ?: return failure(
                AnchorId.MENU_TAB_IS_INCOGNITO,
                if (candidates.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                AnchorResolver.TAB, "tab incognito",
            )
        return methodBinding(AnchorId.MENU_TAB_IS_INCOGNITO, AnchorResolver.TAB, method.name, method.params, method.ret)
    }

    private fun resolveTabUrl(): AnchorBinding {
        val candidates = graph.methods(AnchorResolver.TAB).filter {
            it.name == "getUrl" && it.params.isEmpty() && it.ret == AnchorResolver.GURL_DESC &&
                !ClassGraph.isStatic(it.flags)
        }
        val method = candidates.singleOrNull()
            ?: return failure(
                AnchorId.MENU_TAB_URL,
                if (candidates.isEmpty()) AnchorFailure.MEMBER_MISSING else AnchorFailure.AMBIGUOUS,
                AnchorResolver.TAB, "tab URL",
            )
        return methodBinding(AnchorId.MENU_TAB_URL, AnchorResolver.TAB, method.name, method.params, method.ret)
    }
}
