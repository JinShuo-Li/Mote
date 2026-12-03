package com.dotagent.dot.data

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
