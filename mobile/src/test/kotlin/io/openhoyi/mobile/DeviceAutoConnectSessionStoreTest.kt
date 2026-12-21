package io.openhoyi.mobile

import io.openhoyi.session.DeviceRole
import io.openhoyi.session.DeviceUseSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceAutoConnectSessionStoreTest {
    @Test fun migratesLegacyDevicesSessionKeysOnceAndPreservesDeviceBindings() {
        val legacyDevices = InMemorySessionKvStore(
            linkedMapOf(
                "coffee" to "AA:BB:CC:DD:EE:01",
                "scale" to "AA:BB:CC:DD:EE:02",
                "scaleProtocol" to "bookoo",
                "coffeeAutoEnabled" to true,
                "scaleAutoEnabled" to false,
                "coffeeEverConnected" to true,
                DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID to 7L,
                DeviceAutoConnectSessionStore.KEY_USE_ELAPSED to 42_000L,
                DeviceAutoConnectSessionStore.KEY_USE_WALL to 1_730_000_000_000L,
                DeviceAutoConnectSessionStore.KEY_USE_BOOT to 3,
                DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED to true,
                DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED to false,
                DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_PAUSED_AT to 40_000L,
            ),
        )
        val sessionStore = InMemorySessionKvStore()

        val saved = DeviceAutoConnectSessionStore.loadOrMigrate(sessionStore, legacyDevices)
        assertEquals(
            DeviceUseSession.Saved(
                id = 7L,
                stamp = DeviceUseSession.Stamp(42_000L, 1_730_000_000_000L, 3),
                coffeePaused = true,
                scalePaused = false,
                coffeePausedAtElapsed = 40_000L,
                scalePausedAtElapsed = null,
            ),
            saved,
        )
        // Session keys moved to dedicated store and removed from legacy "devices".
        assertTrue(sessionStore.contains(DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID))
        assertTrue(sessionStore.getBoolean(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED, false))
        assertEquals(40_000L, sessionStore.getLong(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_PAUSED_AT, -1L))
        DeviceAutoConnectSessionStore.ALL_KEYS.forEach { key ->
            assertFalse("Legacy key $key should be cleaned from devices", legacyDevices.contains(key))
        }
        // Binding keys in "devices" stay intact.
        assertEquals("AA:BB:CC:DD:EE:01", legacyDevices.entries["coffee"])
        assertEquals("AA:BB:CC:DD:EE:02", legacyDevices.entries["scale"])
        assertEquals("bookoo", legacyDevices.entries["scaleProtocol"])
        assertEquals(true, legacyDevices.entries["coffeeAutoEnabled"])
        assertEquals(false, legacyDevices.entries["scaleAutoEnabled"])
        assertEquals(true, legacyDevices.entries["coffeeEverConnected"])

        // Subsequent heartbeats and pauses touch only sessionStore, never legacyDevices.
        val devicesWritesBefore = legacyDevices.writeCount
        assertTrue(DeviceAutoConnectSessionStore.persistSaved(
            sessionStore,
            saved!!.copy(stamp = DeviceUseSession.Stamp(57_000L, 1_730_000_015_000L, 3)),
        ))
        assertTrue(DeviceAutoConnectSessionStore.persistPause(sessionStore, DeviceRole.BOOKOO, true, 58_000L))
        assertEquals(devicesWritesBefore, legacyDevices.writeCount)
    }

    @Test fun migratesLegacyPauseFlagsWithoutSessionId() {
        val legacyDevices = InMemorySessionKvStore(
            linkedMapOf(
                "coffee" to "AA:BB:CC:DD:EE:01",
                DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED to true,
                DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED to true,
            ),
        )
        val sessionStore = InMemorySessionKvStore()

        val saved = DeviceAutoConnectSessionStore.loadOrMigrate(sessionStore, legacyDevices)
        assertNull(saved)
        assertTrue(sessionStore.getBoolean(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED, false))
        assertTrue(sessionStore.getBoolean(DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED, false))
        assertFalse(legacyDevices.contains(DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED))
        assertFalse(legacyDevices.contains(DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED))
    }

    @Test fun existingSessionStoreTakesPrecedenceOverStaleLegacyKeys() {
        val legacyDevices = InMemorySessionKvStore(
            linkedMapOf(
                DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID to 1L,
                DeviceAutoConnectSessionStore.KEY_USE_ELAPSED to 1000L,
                DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED to true,
            ),
        )
        val sessionStore = InMemorySessionKvStore(
            linkedMapOf(
                DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID to 9L,
                DeviceAutoConnectSessionStore.KEY_USE_ELAPSED to 90_000L,
                DeviceAutoConnectSessionStore.KEY_USE_WALL to 1_740_000_000_000L,
                DeviceAutoConnectSessionStore.KEY_USE_BOOT to 4,
                DeviceAutoConnectSessionStore.KEY_COFFEE_AUTO_SUPPRESSED to false,
                DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED to false,
            ),
        )

        val saved = DeviceAutoConnectSessionStore.loadOrMigrate(sessionStore, legacyDevices)
        assertEquals(9L, saved?.id)
        assertEquals(false, saved?.coffeePaused)
        assertFalse(legacyDevices.contains(DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID))
    }

    @Test fun failedMigrationWriteDoesNotDeleteLegacyKeysOrLoseInMemoryState() {
        val legacyDevices = InMemorySessionKvStore(
            linkedMapOf(
                DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID to 5L,
                DeviceAutoConnectSessionStore.KEY_USE_ELAPSED to 12_000L,
                DeviceAutoConnectSessionStore.KEY_USE_WALL to 1_735_000_000_000L,
                DeviceAutoConnectSessionStore.KEY_USE_BOOT to 2,
                DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_SUPPRESSED to true,
                DeviceAutoConnectSessionStore.KEY_SCALE_AUTO_PAUSED_AT to 11_000L,
            ),
        )
        val sessionStore = InMemorySessionKvStore(failWrites = true)

        val saved = DeviceAutoConnectSessionStore.loadOrMigrate(sessionStore, legacyDevices)
        assertEquals(5L, saved?.id)
        assertEquals(true, saved?.scalePaused)
        assertEquals(11_000L, saved?.scalePausedAtElapsed)
        assertTrue(legacyDevices.contains(DeviceAutoConnectSessionStore.KEY_USE_SESSION_ID))
        assertEquals(0, legacyDevices.writeCount)
    }
}
