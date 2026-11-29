package dev.cem.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeScopeTest {
    @Test
    fun admitsOnlyStableBrowserMainProcess() {
        assertTrue(ProbeScope.acceptsProcess(false, "com.android.chrome"))
        assertFalse(ProbeScope.acceptsProcess(true, "com.android.chrome"))
        assertFalse(ProbeScope.acceptsProcess(false, "com.android.chrome:sandboxed_process0"))
        assertFalse(ProbeScope.acceptsProcess(false, "com.chrome.beta"))
    }

    @Test
    fun admitsOnlyFirstStablePackageInEligibleProcess() {
        assertTrue(ProbeScope.acceptsPackage(true, "com.android.chrome", true))
        assertFalse(ProbeScope.acceptsPackage(true, "com.android.chrome", false))
        assertFalse(ProbeScope.acceptsPackage(false, "com.android.chrome", true))
        assertFalse(ProbeScope.acceptsPackage(true, "com.google.android.trichromelibrary", true))
    }

    @Test
    fun distinguishesUnavailableSourceNamesWithoutExecutingHostCode() {
        val observations = linkedMapOf<String, String>()
        val loader = object : ClassLoader(null) {}
        ChromeHostProbe.observe(loader) { name, result -> observations[name] = result }
        assertEquals(setOf("web_contents", "render_frame_host", "tab", "profile"), observations.keys)
        assertEquals(setOf("not_visible"), observations.values.toSet())
    }

    @Test
    fun resolvesCandidateWithoutRunningItsInitializer() {
        val observations = linkedMapOf<String, String>()
        ChromeHostProbe.observe(javaClass.classLoader!!) { name, result -> observations[name] = result }
        assertEquals("linkable", observations["web_contents"])
        assertEquals("not_visible", observations["render_frame_host"])
    }
}
