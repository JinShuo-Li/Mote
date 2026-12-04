package com.moteagent.mote.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

class SettingsStoreTest {
    @Test
    fun acceptsWebSocketSchemesAndNormalizesEmptyPath() {
        assertEquals(
            "ws://10.0.2.2:8000/ws",
            SettingsStore.normalizeServerUrl("ws://10.0.2.2:8000/ws"),
        )
        assertEquals(
            "ws://10.0.2.2:8787/ws",
            SettingsStore.normalizeServerUrl("ws://10.0.2.2:8787"),
        )
        assertEquals(
            "wss://dot.example.ts.net/ws",
            SettingsStore.normalizeServerUrl("wss://dot.example.ts.net/ws"),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPlainHttp() {
        SettingsStore.normalizeServerUrl("http://10.0.2.2:8000/ws")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsTokenInUrl() {
        SettingsStore.normalizeServerUrl("ws://10.0.2.2:8000/ws?token=secret")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonWebSocketPath() {
        SettingsStore.normalizeServerUrl("ws://10.0.2.2:8000/api")
    }

    @Test
    fun quietHoursWrapsAcrossMidnight() {
        val quiet = QuietHours(enabled = true, startMinutes = 23 * 60, endMinutes = 7 * 60)
        assertTrue(quiet.isQuiet(LocalTime.of(23, 30)))
        assertTrue(quiet.isQuiet(LocalTime.of(6, 59)))
        assertFalse(quiet.isQuiet(LocalTime.of(7, 0)))
        assertFalse(quiet.isQuiet(LocalTime.of(12, 0)))
        assertFalse(quiet.copy(enabled = false).isQuiet(LocalTime.of(23, 30)))
    }

    @Test
    fun quietHoursHandlesSameDayWindow() {
        val quiet = QuietHours(enabled = true, startMinutes = 13 * 60, endMinutes = 14 * 60)
        assertTrue(quiet.isQuiet(LocalTime.of(13, 15)))
        assertFalse(quiet.isQuiet(LocalTime.of(14, 15)))
    }
}
