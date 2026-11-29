package dev.cem.menu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuProtocolTest {
    @Test
    fun statusWireNamesMatchHostProtocol() {
        assertEquals(
            setOf(
                "NOT_INSTALLED", "ARMED", "INSERTED", "CLICKED",
                "UNSUPPORTED", "FAILED", "ID_CONFLICT",
            ),
            ChromeMenuStatus.values().map { it.wireName }.toSet(),
        )
    }

    @Test
    fun errorCodesMatchHostProtocol() {
        assertEquals(
            setOf("MENU_BINDINGS", "MENU_HOOK", "MENU_ID_CONFLICT"),
            ChromeMenuError.values().map { it.managerCode }.toSet(),
        )
    }

    @Test
    fun titleUsesChromeLocalizedLabels() {
        assertEquals("扩展程序", MenuSpec.title(null, chinese = true))
        assertEquals("扩展程序", MenuSpec.title(0, chinese = true))
        assertEquals("扩展程序 (1)", MenuSpec.title(1, chinese = true))
        assertEquals("Extensions", MenuSpec.title(null, chinese = false))
        assertEquals("Extensions", MenuSpec.title(0, chinese = false))
        assertEquals("Extensions", MenuSpec.title(10_000, chinese = false))
        assertFalse(MenuSpec.title(3, chinese = false).contains("CEM"))
    }

    @Test
    fun onlyAnItemInsertedByThisActivityIsConsumed() {
        assertTrue(shouldConsumeMenuAction(MenuSpec.ITEM_ID, insertedInThisActivity = true))
        assertFalse(shouldConsumeMenuAction(MenuSpec.ITEM_ID, insertedInThisActivity = false))
        assertFalse(shouldConsumeMenuAction(1234, insertedInThisActivity = true))
    }

    @Test
    fun insertionPolicyFailsClosed() {
        assertEquals(
            InsertionDecision.Skip(InsertionSkip.NO_TAB),
            decideInsertion(hasTab = false, incognito = false, existingIds = emptyList()),
        )
        assertEquals(
            InsertionDecision.Skip(InsertionSkip.INCOGNITO),
            decideInsertion(hasTab = true, incognito = true, existingIds = emptyList()),
        )
        assertEquals(
            InsertionDecision.Skip(InsertionSkip.ID_CONFLICT),
            decideInsertion(hasTab = true, incognito = false, existingIds = listOf(MenuSpec.ITEM_ID)),
        )
        assertEquals(
            InsertionDecision.Insert,
            decideInsertion(hasTab = true, incognito = false, existingIds = listOf(1, 2, 3)),
        )
    }

    @Test
    fun menuIdIsNotAnAndroidResourceId() {
        assertEquals(0x0CEC0001, MenuSpec.ITEM_ID)
        assertFalse(MenuSpec.ITEM_ID ushr 24 == 0x7F)
        assertFalse(MenuSpec.ITEM_ID ushr 24 == 0x01)
    }

    @Test
    fun onlyTheAuditedBuildIsAccepted() {
        assertTrue(
            supportsTestedBuild(
                ChromeMenuGate.PACKAGE,
                ChromeMenuGate.VERSION,
                ChromeMenuGate.VERSION_CODE,
                signerMatches = true,
            ),
        )
        assertFalse(supportsTestedBuild("com.example", ChromeMenuGate.VERSION, ChromeMenuGate.VERSION_CODE, true))
        assertFalse(supportsTestedBuild(ChromeMenuGate.PACKAGE, "159.0.0.0", ChromeMenuGate.VERSION_CODE, true))
        assertFalse(supportsTestedBuild(ChromeMenuGate.PACKAGE, ChromeMenuGate.VERSION, ChromeMenuGate.VERSION_CODE + 1, true))
        assertFalse(supportsTestedBuild(ChromeMenuGate.PACKAGE, ChromeMenuGate.VERSION, ChromeMenuGate.VERSION_CODE, false))
        assertFalse(supportsTestedBuild(ChromeMenuGate.PACKAGE, null, ChromeMenuGate.VERSION_CODE, true))
    }
}
