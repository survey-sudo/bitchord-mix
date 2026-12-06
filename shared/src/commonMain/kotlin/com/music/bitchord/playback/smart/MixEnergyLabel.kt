package com.music.bitchord.playback.smart

fun mixEnergyLabel(energy: Int): String = when (energy.coerceIn(0, 100)) {
    in 0..24 -> "Smooth"
    in 25..54 -> "Balanced"
    in 55..79 -> "Energetic"
    else -> "Wild"
}
