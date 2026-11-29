package dev.cem.menu

import android.content.Context
import dev.cem.runtime.install.crx.ChromeWebStore
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * Audited reflection anchors for the Play Stable 158.0.8127.42 ARM64 APK set. Chrome is R8
 * optimized, so these are pinned DEX names; the class names are checked against the build gate in
 * ChromeMenuGate before this class is constructed. Nothing here is invoked until an app menu is
 * actually built, and every semantic key is verified against the produced PropertyModel.
 */
internal class Chrome158MenuBindings(private val classLoader: ClassLoader) {
    private fun cls(name: String): Class<*> = Class.forName(name, false, classLoader)

    private val propertyModelClass = cls(PROPERTY_MODEL)
    private val listItemClass = cls(LIST_ITEM)
    private val modelListClass = cls(MODEL_LIST)
    private val helperClass = cls(HELPER)
    private val keyClass = cls(KEY_SET)
    private val themeClass = cls(THEME)
    private val tabClass = cls(TAB)
    private val providerClass = cls(TAB_PROVIDER)

    val activityClass: Class<*> = cls(ACTIVITY).also {
        check(android.app.Activity::class.java.isAssignableFrom(it)) { "activity shape" }
    }

    /**
     * Exact audited anchors. The build + signer gate in ChromeMenuGate restricts this class to the
     * single signed Chrome build these R8 names were extracted from, so each member is resolved by
     * its pinned name and then checked against the audited descriptor. No broad shape scan remains.
     */
    val createDelegate: Method = activityClass.getMethod(DELEGATE_CREATE).also {
        check(!Modifier.isStatic(it.modifiers)) { "create delegate static" }
        check(it.parameterCount == 0) { "create delegate params" }
        check(it.returnType.name == DELEGATE_BASE) { "create delegate return" }
        check(!it.returnType.isInterface && Modifier.isAbstract(it.returnType.modifiers)) {
            "create delegate abstract"
        }
    }

    val menuAction: Method = activityClass.declaredMethods.single { method ->
        method.name == MENU_ACTION &&
            !Modifier.isStatic(method.modifiers) &&
            method.parameterCount == 4 &&
            method.parameterTypes[0] == Int::class.javaPrimitiveType &&
            method.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
            method.parameterTypes[2] == android.os.Bundle::class.java &&
            method.parameterTypes[3].name == MENU_ACTION_PARAM &&
            method.returnType == Boolean::class.javaPrimitiveType
    }

    private val buildBase: Method = helperClass
        .getMethod(
            BUILD_BASE,
            themeClass,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        .also {
            check(Modifier.isStatic(it.modifiers)) { "build base static" }
            check(it.returnType.name == BUILD_BASE_RETURN) { "build base return" }
        }

    private val buildModel: Method = buildBase.returnType
        .getMethod(BUILD_MODEL)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) {
                "build model shape"
            }
            check(it.returnType == propertyModelClass) { "build model return" }
        }

    private val createStandardItem: Method = helperClass
        .getMethod(CREATE_STANDARD_ITEM, propertyModelClass, Boolean::class.javaPrimitiveType)
        .also {
            check(Modifier.isStatic(it.modifiers) && it.returnType == listItemClass) {
                "standard list item shape"
            }
        }

    private val modelData: Field = propertyModelClass.getField(MODEL_DATA_FIELD).also {
        check(Map::class.java.isAssignableFrom(it.type)) { "property model data" }
    }

    private val itemType: Field = listItemClass.getField(ITEM_TYPE_FIELD).also {
        check(!Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType) {
            "list item type field"
        }
    }

    private val itemModel: Field = listItemClass.getField(ITEM_MODEL_FIELD).also {
        check(!Modifier.isStatic(it.modifiers) && it.type == propertyModelClass) {
            "list item model field"
        }
    }

    private val idKey = checkNotNull(keyClass.getField(ID_KEY_FIELD).get(null))
    private val titleKey = checkNotNull(keyClass.getField(TITLE_KEY_FIELD).get(null))
    private val iconKey = checkNotNull(keyClass.getField(ICON_KEY_FIELD).get(null))

    private val setObject: Method = propertyModelClass
        .getMethod(SET_OBJECT, titleKey.javaClass, Any::class.java)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE) {
                "property setter shape"
            }
        }

    private val themeField: Field = createDelegate.returnType.getField(THEME_FIELD).also {
        check(!Modifier.isStatic(it.modifiers) && it.type == themeClass) { "theme field" }
    }

    private val providerField: Field = createDelegate.returnType
        .getField(TAB_PROVIDER_FIELD)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.type == providerClass) {
                "tab provider field"
            }
        }

    private val contextField: Field = createDelegate.returnType.getField(CONTEXT_FIELD).also {
        check(!Modifier.isStatic(it.modifiers) && Context::class.java.isAssignableFrom(it.type)) {
            "context field"
        }
    }

    /**
     * The audited supplier accessor returns Tab directly. Resolution is by exact name and then by
     * the audited return type, so the synthetic Supplier#get()Ljava/lang/Object; bridge is unused.
     */
    private val providerGet: Method = providerClass.getMethod(PROVIDER_GET).also {
        check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) {
            "tab supplier shape"
        }
        check(it.returnType == tabClass) { "tab supplier return" }
    }

    private val isIncognito: Method = tabClass.getMethod(TAB_IS_INCOGNITO).also {
        check(it.returnType == Boolean::class.javaPrimitiveType) { "tab incognito shape" }
    }

    /**
     * ModelList is a ListModelBase (SimpleList), not a java.util.List. Its native API notifies the
     * adapter, and add(int, Object) also lets the adapter insert into the visible menu section.
     */
    private val listSizeMethod: Method = modelListClass.getMethod(LIST_SIZE).also {
        check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) { "list size shape" }
        check(it.returnType == Int::class.javaPrimitiveType) { "list size return" }
    }

    private val listGetMethod: Method = modelListClass
        .getMethod(LIST_GET, Int::class.javaPrimitiveType)
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 1) { "list get shape" }
            check(Any::class.java.isAssignableFrom(it.returnType)) { "list get return" }
        }

    private val listAddMethod: Method = modelListClass
        .getMethod(
            LIST_ADD,
            Int::class.javaPrimitiveType,
            Any::class.java,
        )
        .also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 2) { "list add shape" }
            check(it.returnType == Void.TYPE) { "list add return" }
        }

    fun buildListMethod(delegateClass: Class<*>): Method =
        delegateClass.getMethod(BUILD_LIST).also {
            check(!Modifier.isStatic(it.modifiers) && it.parameterCount == 0) {
                "build menu list shape"
            }
            check(it.returnType == modelListClass) { "build menu list return" }
        }

    fun tab(delegate: Any): Any? = providerGet.invoke(providerField.get(delegate))

    fun tabIsIncognito(tab: Any): Boolean = isIncognito.invoke(tab) == true

    private val tabUrl by lazy {
        tabClass.getMethod("getUrl").also {
            check(!Modifier.isStatic(it.modifiers) && it.returnType === cls("org.chromium.url.GURL"))
        }
    }
    private val canonicalUrl by lazy {
        // GURL.k() is the checked canonical spec accessor on the audited base DEX.
        tabUrl.returnType.getMethod("k").also {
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

    companion object {
        const val ACTIVITY = "org.chromium.chrome.browser.ChromeTabbedActivity"
        const val TAB = "org.chromium.chrome.browser.tab.Tab"
        const val TAB_PROVIDER = "org.chromium.chrome.browser.ActivityTabProvider"
        const val PROPERTY_MODEL = "org.chromium.ui.modelutil.PropertyModel"

        // R8 names pinned to Chrome 158.0.8127.42 (812704204), audited from the installed APKs.
        const val HELPER = "wx0"
        const val KEY_SET = "sx0"
        const val LIST_ITEM = "zxf"
        const val THEME = "tx0"

        const val DELEGATE_BASE = "jy0"
        const val DELEGATE_TABBED = "gbs"
        const val MODEL_LIST = "ayf"
        const val LIST_SIZE = "size"
        const val LIST_GET = "get"
        const val LIST_ADD = "add"
        const val BUILD_BASE = "a"
        const val BUILD_BASE_RETURN = "yul"
        const val BUILD_MODEL = "a"
        const val BUILD_LIST = "f"
        const val CREATE_STANDARD_ITEM = "n"
        const val SET_OBJECT = "s"
        const val DELEGATE_CREATE = "i2"
        const val MENU_ACTION = "S2"
        const val MENU_ACTION_PARAM = "ogh"
        const val PROVIDER_GET = "f"
        const val TAB_IS_INCOGNITO = "isIncognito"
        const val THEME_FIELD = "q"
        const val TAB_PROVIDER_FIELD = "c"
        const val CONTEXT_FIELD = "a"
        const val MODEL_DATA_FIELD = "b"
        const val ITEM_TYPE_FIELD = "a"
        const val ITEM_MODEL_FIELD = "b"
        const val ID_KEY_FIELD = "a"
        const val TITLE_KEY_FIELD = "b"
        const val ICON_KEY_FIELD = "l"
    }
}
