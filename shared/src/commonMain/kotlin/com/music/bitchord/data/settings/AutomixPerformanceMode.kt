package com.music.bitchord.data.settings

/**
 * CPU budget for Automix's background inference (stems and the UMX fallback),
 * not its audible mix algorithm. The thread counts are what the Settings
 * subtitles promise verbatim ("1 thread", "2 threads", "4 threads") and every
 * stem engine honors them via `OrtStemEngine.stemWorkerThreads`.
 */
enum class AutomixPerformanceMode(val inferenceThreads: Int) {
    EFFICIENT(1),
    BALANCED(2),
    PERFORMANCE(4),
    ;
}
