package dev.cem.runtime.api

import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class PlatformInfoTest {
    @Test
    fun mapsDesktopPlatforms() {
        assertEquals(
            PlatformInfo(os = "win", arch = "x86-64"),
            PlatformInfo.fromSystemProperties("Windows 11", "amd64", "OpenJDK 64-Bit Server VM"),
        )
        assertEquals(
            PlatformInfo(os = "mac", arch = "arm64"),
            PlatformInfo.fromSystemProperties("Mac OS X", "aarch64", "OpenJDK 64-Bit Server VM"),
        )
        assertEquals(
            PlatformInfo(os = "linux", arch = "riscv64"),
            PlatformInfo.fromSystemProperties("Linux", "riscv64", "OpenJDK 64-Bit Server VM"),
        )
    }

    @Test
    fun detectsAndroidFromTheRuntime() {
        assertEquals(
            PlatformInfo(os = "android", arch = "arm64"),
            PlatformInfo.fromSystemProperties("Linux", "aarch64", "Dalvik"),
        )
        assertEquals(
            PlatformInfo(os = "android", arch = "arm"),
            PlatformInfo.fromSystemProperties("Linux", "armv7l", "ART"),
        )
    }

    @Test
    fun serializesChromeEnumSpellings() {
        val json = PlatformInfo(os = "android", arch = "arm64").toJson()
        assertEquals("android", json["os"]!!.jsonPrimitive.content)
        assertEquals("arm64", json["arch"]!!.jsonPrimitive.content)
    }
}
