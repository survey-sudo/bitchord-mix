package com.music.bitchord.data.settings

import android.content.SharedPreferences
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.contracts.MixEnergyMode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class MixEnergyPreferencesTest {
    @Test fun absentAndLegacyModesBecomeAutoWithoutLosingManualValue() {
        for (initial in listOf(emptyMap(), mapOf(MixEnergyPreferences.ENERGY to 82),
            mapOf(MixEnergyPreferences.LEGACY_LEVEL to "FESTIVAL"), mapOf(MixEnergyPreferences.MODE to "invalid"))) {
            val store = Preferences(initial)
            val value = MixEnergyPreferences.read(store.prefs)
            assertEquals(MixEnergyMode.AUTO, MixEnergyPreferences.readMode(store.prefs))
            assertEquals(value, MixEnergyPreferences.read(store.prefs))
            assertEquals(MixEnergyMode.AUTO, MixEnergyPreferences.readMode(store.prefs))
        }
    }

    @Test fun sliderSelectsManualAtomicallyAndAutoPreservesRollbackValue() {
        val store = Preferences(emptyMap())
        MixEnergyPreferences.write(store.prefs, 82)
        assertEquals(1, store.transactions)
        assertEquals(MixEnergyMode.MANUAL, MixEnergyPreferences.readMode(store.prefs))
        assertEquals("FESTIVAL", store.values[MixEnergyPreferences.LEGACY_LEVEL])
        MixEnergyPreferences.writeMode(store.prefs, MixEnergyMode.AUTO)
        MixEnergyPreferences.writeMode(store.prefs, MixEnergyMode.AUTO)
        assertEquals(82, MixEnergyPreferences.read(store.prefs))
        assertEquals(MixEnergyMode.AUTO, MixEnergyPreferences.readMode(store.prefs))
        val restored = Preferences(store.values.toMap())
        assertEquals(82, MixEnergyPreferences.read(restored.prefs))
        assertEquals(MixEnergyMode.AUTO, MixEnergyPreferences.readMode(restored.prefs))
    }

    @Test fun autoResetRestoresFreshInstallModeAtEveryManualDialValue() {
        val freshInstallMode = MixEnergyPreferences.readMode(Preferences(emptyMap()).prefs)
        assertEquals(MixEnergyMode.AUTO, freshInstallMode)
        for (energy in 0..100) {
            val store = Preferences(emptyMap())
            MixEnergyPreferences.write(store.prefs, energy)
            assertEquals(MixEnergyMode.MANUAL, MixEnergyPreferences.readMode(store.prefs))

            MixEnergyPreferences.writeMode(store.prefs, MixEnergyMode.AUTO)

            assertEquals(freshInstallMode, MixEnergyPreferences.readMode(store.prefs))
            val reloaded = Preferences(store.values.toMap())
            assertEquals(freshInstallMode, MixEnergyPreferences.readMode(reloaded.prefs))
            assertEquals("Auto is a mode reset, not a fixed energy", energy, MixEnergyPreferences.read(reloaded.prefs))
        }
    }

    @Test fun legacyBackupsMigrateIdempotentlyWithDefaultPreserved() {
        for ((level, expected) in listOf(null to 0, "SUBTLE" to 0, "CLUB" to 50, "FESTIVAL" to 100, "invalid" to 0)) {
            val store = Preferences(level?.let { mapOf(MixEnergyPreferences.LEGACY_LEVEL to it) }.orEmpty())
            assertEquals(expected, MixEnergyPreferences.read(store.prefs))
            assertEquals(expected, store.values[MixEnergyPreferences.ENERGY])
            assertEquals(legacyLevelForEnergy(expected).name, store.values[MixEnergyPreferences.LEGACY_LEVEL])
            assertEquals(1, store.transactions)
            assertEquals(expected, MixEnergyPreferences.read(store.prefs))
            assertEquals("Reload must not remigrate", 1, store.transactions)
        }
    }

    @Test fun canonicalBackupWinsAndLegacyProjectionIsRepaired() {
        val store = Preferences(mapOf(MixEnergyPreferences.ENERGY to 72, MixEnergyPreferences.LEGACY_LEVEL to "SUBTLE"))
        assertEquals(72, MixEnergyPreferences.read(store.prefs))
        assertEquals("FESTIVAL", store.values[MixEnergyPreferences.LEGACY_LEVEL])
        assertEquals(1, store.transactions)
    }

    @Test fun updatesClampAndDualWriteEveryLegacyBoundaryInOneTransaction() {
        val store = Preferences(emptyMap())
        for ((value, expected, level) in listOf(
            Triple(-9, 0, "SUBTLE"), Triple(24, 24, "SUBTLE"), Triple(34, 34, "CLUB"),
            Triple(66, 66, "CLUB"), Triple(67, 67, "FESTIVAL"), Triple(130, 100, "FESTIVAL"),
        )) {
            val before = store.transactions
            assertEquals(expected, MixEnergyPreferences.write(store.prefs, value))
            assertEquals(expected, store.values[MixEnergyPreferences.ENERGY])
            assertEquals(level, store.values[MixEnergyPreferences.LEGACY_LEVEL])
            assertEquals(before + 1, store.transactions)
            assertEquals(expected, MixEnergyPreferences.read(store.prefs))
            assertEquals(before + 1, store.transactions)
        }
    }

    @Test fun malformedCanonicalRangeIsRepairedOnce() {
        val store = Preferences(mapOf(MixEnergyPreferences.ENERGY to 150))
        assertEquals(100, MixEnergyPreferences.read(store.prefs))
        assertEquals(100, MixEnergyPreferences.read(store.prefs))
        assertEquals(1, store.transactions)
    }

    /** Tests the real preference transactions without Android lifecycle or storage. */
    private class Preferences(initial: Map<String, Any>) {
        val values = initial.toMutableMap()
        var transactions = 0
        val prefs = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "contains" -> values.containsKey(args!![0])
                "getInt", "getString" -> values[args!![0]] ?: args[1]
                "edit" -> {
                    val pending = mutableMapOf<String, Any>()
                    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, edit, params ->
                        when (edit.name) {
                            "putInt", "putString" -> { pending[params!![0] as String] = params[1]; proxy }
                            "apply", "commit" -> { values.putAll(pending); transactions++; if (edit.name == "commit") true else null }
                            else -> error("Unexpected editor call ${edit.name}")
                        }
                    }
                }
                else -> error("Unexpected preference call ${method.name}")
            }
        } as SharedPreferences
    }
}
