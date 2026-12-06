package com.music.bitchord.data.settings

import android.content.SharedPreferences
import com.music.bitchord.djmix.core.contracts.DjLevel
import com.music.bitchord.djmix.core.contracts.defaultEnergyFor
import com.music.bitchord.djmix.core.contracts.legacyLevelForEnergy

/** Canonical value and rollback projection share one preference transaction, including restore. */
internal object MixEnergyPreferences {
    const val ENERGY = "automix_energy"
    const val LEGACY_LEVEL = "automix_dj_level"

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
        ) write(prefs, energy)
        return energy
    }

    fun write(prefs: SharedPreferences, value: Int): Int {
        val energy = value.coerceIn(0, 100)
        prefs.edit().putInt(ENERGY, energy)
            .putString(LEGACY_LEVEL, legacyLevelForEnergy(energy).name).apply()
        return energy
    }
}
