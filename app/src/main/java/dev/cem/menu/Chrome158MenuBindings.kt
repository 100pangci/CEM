package dev.cem.menu

import android.content.Context
import dev.cem.host.discovery.MenuAnchorProfile
import dev.cem.runtime.install.crx.ChromeWebStore
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * Audited reflection anchors supplied by the host adapter profile for one exact Chrome build. The
 * build/signature gate is applied before this class is constructed. Nothing here is invoked until an
 * app menu is actually built, and every semantic key is verified against the produced PropertyModel.
 */
internal class Chrome158MenuBindings(
    private val classLoader: ClassLoader,
    private val profile: MenuAnchorProfile,
) {
    private fun cls(name: String): Class<*> = Class.forName(name, false, classLoader)

    private val propertyModelClass = cls(profile.propertyModel)
    private val listItemClass = cls(profile.listItem)
    private val modelListClass = cls(profile.modelList)
    private val helperClass = cls(profile.helper)
    private val keyClass = cls(profile.keySet)
    private val themeClass = cls(profile.theme)
    private val tabClass = cls(profile.tab)
    private val providerClass = cls(profile.tabProvider)
    private val gurlClass = cls(profile.gurl)

    val activityClass: Class<*> = cls(profile.activity).also {
        check(android.app.Activity::class.java.isAssignableFrom(it)) { "activity shape" }
    }

    /**
     * Exact audited anchors. The build + signer gate restricts this class to the signed Chrome
     * builds these names were extracted from, so each member is resolved by its pinned name and then
     * checked against the audited descriptor.
     */
    val createDelegate: Method = activityClass.getMethod(profile.delegateCreate).also {
        check(!Modifier.isStatic(it.modifiers)) { "create delegate static" }
        check(it.parameterCount == 0) { "create delegate params" }
        check(it.returnType.name == profile.delegateBase) { "create delegate return" }
        check(!it.returnType.isInterface && Modifier.isAbstract(it.returnType.modifiers)) {
            "create delegate abstract"
        }
    }

    val menuAction: Method = activityClass.declaredMethods.single { method ->
        method.name == profile.menuAction &&
            !Modifier.isStatic(method.modifiers) &&
            method.parameterCount == 4 &&
            method.parameterTypes[0] == Int::class.javaPrimitiveType &&
            method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
            method.parameterTypes[2] == android.os.Bundle::class.java &&
            method.parameterTypes[3].name == profile.menuActionParam &&
            method.returnType == Boolean::class.javaPrimitiveType
    }

    private val buildBase: Method = helperClass
        .getMethod(
            profile.buildBase,
            themeClass,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        .also {
            check(Modifier.isStatic(it.modifiers)) { "build base static" }
            check(it.returnType.name == profile.buildBaseReturn) { "build base return" }
        }

    private val buildModel: Method = buildBase.returnType
        .getMethod(profile.buildModel)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) {
                "build model shape"
            }
            check(it.returnType == propertyModelClass) { "build model return" }
        }

    private val createStandardItem: Method = helperClass
        .getMethod(profile.createStandardItem, propertyModelClass, Boolean::class.javaPrimitiveType)
        .also {
            check(Modifier.isStatic(it.modifiers) && it.returnType == listItemClass) {
                "standard list item shape"
            }
        }

    private val modelData: Field = propertyModelClass.getField(profile.modelDataField).also {
        check(Map::class.java.isAssignableFrom(it.type)) { "property model data" }
    }

    private val itemType: Field = listItemClass.getField(profile.itemTypeField).also {
        check(!Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType) {
            "list item type field"
        }
    }

    private val itemModel: Field = listItemClass.getField(profile.itemModelField).also {
        check(!Modifier.isStatic(it.modifiers) && it.type == propertyModelClass) {
            "list item model field"
        }
    }

    private val idKey = checkNotNull(keyClass.getField(profile.idKeyField).get(null))
    private val titleKey = checkNotNull(keyClass.getField(profile.titleKeyField).get(null))
    private val iconKey = checkNotNull(keyClass.getField(profile.iconKeyField).get(null))

    private val setObject: Method = propertyModelClass
        .getMethod(profile.setObject, titleKey.javaClass, Any::class.java)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE) {
                "property setter shape"
            }
        }

    private val themeField: Field = createDelegate.returnType.getField(profile.themeField).also {
        check(!Modifier.isStatic(it.modifiers) && it.type == themeClass) { "theme field" }
    }

    private val providerField: Field = createDelegate.returnType
        .getField(profile.tabProviderField)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.type == providerClass) {
                "tab provider field"
            }
        }

    private val contextField: Field = createDelegate.returnType.getField(profile.contextField).also {
        check(!Modifier.isStatic(it.modifiers) && Context::class.java.isAssignableFrom(it.type)) {
            "context field"
        }
    }

    /**
     * The audited supplier accessor returns Tab directly. Resolution is by exact name and then by
     * the audited return type, so the synthetic Supplier#get() bridge is unused.
     */
    private val providerGet: Method = providerClass.getMethod(profile.providerGet).also {
        check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) {
            "tab supplier shape"
        }
        check(it.returnType == tabClass) { "tab supplier return" }
    }

    private val isIncognito: Method = tabClass.getMethod(profile.tabIsIncognito).also {
        check(it.returnType == Boolean::class.javaPrimitiveType) { "tab incognito shape" }
    }

    /**
     * ModelList is a ListModelBase (SimpleList), not a java.util.List. Its native API notifies the
     * adapter, and add(int, Object) also lets the adapter insert into the visible menu section.
     */
    private val listSizeMethod: Method = modelListClass.getMethod(profile.listSize).also {
        check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) { "list size shape" }
        check(it.returnType == Int::class.javaPrimitiveType) { "list size return" }
    }

    private val listGetMethod: Method = modelListClass
        .getMethod(profile.listGet, Int::class.javaPrimitiveType)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 1) { "list get shape" }
            check(Any::class.java.isAssignableFrom(it.returnType)) { "list get return" }
        }

    private val listAddMethod: Method = modelListClass
        .getMethod(
            profile.listAdd,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 2) { "list add shape" }
            check(it.returnType == Void.TYPE) { "list add return" }
        }

    fun buildListMethod(delegateClass: Class<*>): Method =
        delegateClass.getMethod(profile.buildList).also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) {
                "build menu list shape"
            }
            check(it.returnType == modelListClass) { "build menu list return" }
        }

    fun tab(delegate: Any): Any? = providerGet.invoke(providerField.get(delegate))

    fun tabIsIncognito(tab: Any): Boolean = isIncognito.invoke(tab) == true

    private val tabUrl by lazy {
        tabClass.getMethod(profile.tabUrl).also {
            check(!Modifier.isStatic(it.modifiers) && it.returnType === gurlClass)
        }
    }
    private val canonicalUrl by lazy {
        // GURL.k() is the checked canonical spec accessor on the audited base DEX.
        gurlClass.getMethod(profile.gurlCanonical).also {
            check(!Modifier.isStatic(it.modifiers) && it.returnType === String::class.java)
        }
    }

    fun storePageId(tab: Any): String? {
        val url = tabUrl.invoke(tab) ?: return null
        return (canonicalUrl.invoke(url) as? String)?.let(ChromeWebStore::detailPageId)
    }

    /** The delegate context is the ChromeTabbedActivity for the menu being built. */
    fun activity(delegate: Any): android.app.Activity? = contextField.get(delegate) as? android.app.Activity

    /** Chrome may run with an app-locale override, so read the delegate context, not Locale. */
    fun isChinese(delegate: Any): Boolean {
        val context = contextField.get(delegate) as? Context ?: return false
        val locales = context.resources.configuration.locales
        val language = if (locales.isEmpty) Locale.getDefault().language else locales[0].language
        return language.equals("zh", ignoreCase = true)
    }

    /**
     * Returns null when any existing item lacks the audited shape. The caller then leaves the list
     * untouched instead of guessing at an unknown model layout.
     */
    fun existingIds(list: Any): List<Int>? {
        val size = listSizeMethod.invoke(list) as? Int ?: return null
        val ids = ArrayList<Int>(size)
        for (index in 0 until size) {
            val item = listGetMethod.invoke(list, index) ?: return null
            val model = itemModel.get(item) ?: return null
            val data = modelData.get(model) as? Map<*, *> ?: return null
            ids += data[idKey] as? Int ?: -1
        }
        return ids
    }

    fun addItem(list: Any, index: Int, item: Any) {
        listAddMethod.invoke(list, index, item)
    }

    fun buildItem(delegate: Any, title: String): Any {
        val theme = themeField.get(delegate)
        val builder = buildBase.invoke(null, theme, MenuSpec.ITEM_ID, false)
            ?: throw MenuBindingMismatch("base model builder returned null")
        val model = buildModel.invoke(builder)
            ?: throw MenuBindingMismatch("property model returned null")
        val data = modelData.get(model) as? Map<*, *>
            ?: throw MenuBindingMismatch("property model data missing")
        if (data[idKey] != MenuSpec.ITEM_ID) {
            throw MenuBindingMismatch("menu item id key mismatch")
        }
        setObject.invoke(model, titleKey, title)
        if (data[titleKey] != title) {
            throw MenuBindingMismatch("menu title key mismatch")
        }
        val icon = (contextField.get(delegate) as? Context)?.let(::PuzzleIconDrawable)
        if (icon != null) {
            setObject.invoke(model, iconKey, icon)
            if (data[iconKey] !== icon) {
                throw MenuBindingMismatch("menu icon key mismatch")
            }
        }
        val item = createStandardItem.invoke(null, model, icon != null)
            ?: throw MenuBindingMismatch("standard item returned null")
        if (itemModel.get(item) !== model) throw MenuBindingMismatch("list item model mismatch")
        if (itemType.getInt(item) !in 0..1) throw MenuBindingMismatch("list item type mismatch")
        return item
    }
}
