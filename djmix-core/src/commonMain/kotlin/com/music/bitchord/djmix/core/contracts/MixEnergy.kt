package com.music.bitchord.djmix.core.contracts

const val MIX_MAX_STRETCH = 0.12
/** Max symmetric per-deck stretch (covers folded BPM ratios up to ~16.6% with geometric pivot). */
const val MIX_MAX_PER_DECK_STRETCH = 0.08
const val MIX_MAX_ENTRY_SKIP_SECONDS = 64.0

/** AUTO follows this pair; MANUAL preserves the owner's 0..100 override. */
enum class MixEnergyMode { AUTO, MANUAL }

fun defaultEnergyFor(djLevel: DjLevel): Int = when (djLevel) {
    DjLevel.SUBTLE -> 0
    DjLevel.CLUB -> 50
    DjLevel.FESTIVAL -> 100
}

fun legacyLevelForEnergy(energy: Int): DjLevel = when (energy.coerceIn(0, 100)) {
    in 0..33 -> DjLevel.SUBTLE
    in 34..66 -> DjLevel.CLUB
    else -> DjLevel.FESTIVAL
}

fun energyFraction(energy: Int): Double = energy.coerceIn(0, 100) / 100.0
