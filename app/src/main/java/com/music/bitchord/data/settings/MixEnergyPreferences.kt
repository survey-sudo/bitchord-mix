package com.music.bitchord.data.settings

import android.content.SharedPreferences
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.defaultEnergyFor
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy
import com.music.bitchord.djmix.core.contracts.MixEnergyMode

/** Canonical value and rollback projection share one preference transaction, including restore. */
internal object MixEnergyPreferences {
    const val ENERGY = "automix_energy"
    const val LEGACY_LEVEL = "automix_dj_level"
    const val MODE = "automix_energy_mode"

    // Old versions wrote ENERGY even for untouched installs. Its presence cannot prove intent.
    fun readMode(prefs: SharedPreferences): MixEnergyMode =
        runCatching { MixEnergyMode.valueOf(prefs.getString(MODE, null).orEmpty()) }.getOrDefault(MixEnergyMode.AUTO)

    fun writeMode(prefs: SharedPreferences, mode: MixEnergyMode) {
        prefs.edit().putString(MODE, mode.name).apply()
    }

    fun read(prefs: SharedPreferences): Int {
        val energy = if (prefs.contains(ENERGY)) {
            prefs.getInt(ENERGY, 0).coerceIn(0, 100)
        } else {
            val level = runCatching { DjLevel.valueOf(prefs.getString(LEGACY_LEVEL, null).orEmpty()) }
                .getOrDefault(DjLevel.SUBTLE)
            defaultEnergyFor(level)
        }
        if (!prefs.contains(ENERGY) || prefs.getInt(ENERGY, 0) != energy ||
            prefs.getString(LEGACY_LEVEL, null) != legacyLevelForEnergy(energy).name
        ) persistValue(prefs, energy)
        return energy
    }

    fun write(prefs: SharedPreferences, value: Int): Int {
        return persistValue(prefs, value, MixEnergyMode.MANUAL)
    }

    private fun persistValue(prefs: SharedPreferences, value: Int, mode: MixEnergyMode? = null): Int {
        val energy = value.coerceIn(0, 100)
        val editor = prefs.edit().putInt(ENERGY, energy)
            .putString(LEGACY_LEVEL, legacyLevelForEnergy(energy).name)
        mode?.let { editor.putString(MODE, it.name) }
        editor.apply()
        return energy
    }
}
