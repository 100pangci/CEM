package dev.cem.menu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuShapesTest {
    private abstract class FakeDelegateBase {
        abstract fun build(): FakeModelList
    }

    private class FakeDelegate : FakeDelegateBase() {
        override fun build(): FakeModelList = FakeModelList()
    }

    private class FakeModelList {
        @JvmField val items = ArrayList<Any>()
    }

    private class FakeActivity {
        fun create(): FakeDelegateBase = FakeDelegate()
        fun action(id: Int, fromMenu: Boolean, extra: String?): Boolean = false
        fun wrongReturn(id: Int, fromMenu: Boolean): Int = 0
        fun wrongFirst(first: String, second: Boolean): Boolean = false
        fun interfaceResult(): FakeInterfaceResult = FakeInterfaceResultImpl()
        fun abstractResult(): FakeAbstractResult = FakeAbstractResultImpl()
    }

    private interface FakeInterfaceResult {
        fun items(): FakeModelList
    }

    private class FakeInterfaceResultImpl : FakeInterfaceResult {
        override fun items(): FakeModelList = FakeModelList()
    }

    private abstract class FakeAbstractResult {
        abstract fun items(): FakeModelList
    }

    private class FakeAbstractResultImpl : FakeAbstractResult() {
        override fun items(): FakeModelList = FakeModelList()
    }

    private fun method(name: String): java.lang.reflect.Method = when (name) {
        "create" -> FakeActivity::class.java.getDeclaredMethod("create")
        "action" -> FakeActivity::class.java.getDeclaredMethod(
            "action",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            String::class.java,
        )
        "wrongReturn" -> FakeActivity::class.java.getDeclaredMethod(
            "wrongReturn",
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        "wrongFirst" -> FakeActivity::class.java.getDeclaredMethod(
            "wrongFirst",
            String::class.java,
            Boolean::class.javaPrimitiveType,
        )
        "interfaceResult" -> FakeActivity::class.java.getDeclaredMethod("interfaceResult")
        "abstractResult" -> FakeActivity::class.java.getDeclaredMethod("abstractResult")
        else -> throw IllegalArgumentException(name)
    }

    @Test
    fun createDelegateRequiresAnAbstractClassReturn() {
        assertTrue(MenuShapes.isCreateDelegate(method("create")))
        assertTrue(MenuShapes.isCreateDelegate(method("abstractResult")))
        assertFalse(MenuShapes.isCreateDelegate(method("interfaceResult")))
    }

    @Test
    fun recognizesTheCreateDelegateShape() {
        assertTrue(MenuShapes.isCreateDelegate(method("create")))
        assertFalse(MenuShapes.isCreateDelegate(method("action")))
    }

    @Test
    fun recognizesTheMenuActionShape() {
        assertTrue(MenuShapes.isMenuAction(method("action")))
        assertFalse(MenuShapes.isMenuAction(method("wrongReturn")))
        assertFalse(MenuShapes.isMenuAction(method("wrongFirst")))
        assertFalse(MenuShapes.isMenuAction(method("create")))
    }

    @Test
    fun recognizesTheBuildListShape() {
        val concrete = FakeDelegate::class.java.getDeclaredMethod("build")
        val abstract = FakeDelegateBase::class.java.getDeclaredMethod("build")
        assertTrue(MenuShapes.isBuildList(concrete))
        assertFalse(MenuShapes.isBuildList(abstract))
        assertFalse(MenuShapes.isBuildList(method("create")))
    }

    @Test
    fun listDetectionWalksSuperclasses() {
        assertTrue(MenuShapes.hasArrayListField(FakeModelList::class.java))
        assertFalse(MenuShapes.hasArrayListField(String::class.java))
    }

    @Test
    fun uniqueRejectsAmbiguity() {
        val methods = listOf(method("action"), method("action"))
        assertNull(MenuShapes.unique(methods.filter { it.name == "missing" }, { true }, "missing"))
        try {
            MenuShapes.unique(methods, { true }, "ambiguous")
            throw AssertionError("expected ambiguity")
        } catch (expected: MenuBindingMismatch) {
            assertEquals("ambiguous ambiguous", expected.message)
        }
    }
}
