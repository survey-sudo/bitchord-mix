package com.music.bitchord.playback.djmix

import com.music.bitchord.playback.smart.AutomixDspAssist
import com.music.bitchord.playback.smart.AutomixExecutionProvider
import com.music.bitchord.playback.smart.NpuRuntime
import com.music.bitchord.playback.smart.NpuSession

/**
 * Reports the execution provider that actually runs AutoMix inference on this device. The
 * production build ships CPU ORT with XNNPACK for FP32 analysis models; recurrent stem models
 * (SCNet / UMX) are CPU-only. QNN is reported only after the runtime gate/self-test admits it.
 */
internal fun automixExecutionProvider(dspAssist: AutomixDspAssist): AutomixExecutionProvider {
    if (NpuRuntime.productionQnnAllowed()) return AutomixExecutionProvider.QNN_HTP
    if (dspAssist == AutomixDspAssist.SCNET_4_STEM || dspAssist == AutomixDspAssist.VOCALS_2_STEM) {
        return AutomixExecutionProvider.CPU
    }
    return if (runCatching { NpuSession.preferXnnpack }.getOrDefault(false)) {
        AutomixExecutionProvider.CPU_XNNPACK
    } else {
        AutomixExecutionProvider.CPU
    }
}
