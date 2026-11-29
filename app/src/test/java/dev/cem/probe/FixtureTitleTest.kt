package dev.cem.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FixtureTitleTest {
    @Test
    fun onlyExactFixtureTitlesProduceLabels() {
        assertEquals(FixtureTitle.A1, FixtureTitle.match("CEM Phase 0 A1 [2c8a]"))
        assertEquals(FixtureTitle.A2, FixtureTitle.match("CEM Phase 0 A2 [2c8a]"))
        assertEquals(FixtureTitle.B1, FixtureTitle.match("CEM Phase 0 B1 [2c8a]"))
        assertNull(FixtureTitle.match("CEM Phase 0 B1 [2c8a] other"))
        assertNull(FixtureTitle.match("generic title"))
        assertNull(FixtureTitle.match(null))
    }
}
