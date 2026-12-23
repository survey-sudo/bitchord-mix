package com.music.bitchord.data.settings

/**
 * CPU budget for Automix's background inference (stems and the UMX fallback),
 * not its audible mix algorithm. The thread counts are what the Settings
 * subtitles promise; wiring them into the 4-stem engine is staged on
 * test/stem-thread-modes pending a phone A/B (see STEM-SCHEDULE.md).
 */
enum class AutomixPerformanceMode(val inferenceThreads: Int) {
    EFFICIENT(1),
    BALANCED(2),
    PERFORMANCE(4),
    ;
}
