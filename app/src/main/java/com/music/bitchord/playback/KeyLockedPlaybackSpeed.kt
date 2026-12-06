package com.music.bitchord.playback

import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player

internal fun Player.setKeyLockedPlaybackSpeed(speed: Float) {
    if (playbackParameters.pitch == 1f) setPlaybackSpeed(speed)
    else playbackParameters = PlaybackParameters(speed, 1f)
}
