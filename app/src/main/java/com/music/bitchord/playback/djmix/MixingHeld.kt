package com.music.bitchord.playback.djmix

import com.music.bitchord.data.listentogether.ListenTogether
import com.music.bitchord.data.settings.AppSettings

/**
 * Nothing is blended while this holds: in a party every member would start the next track at a
 * moment of their own, and under Karaoke (upstream 1.11.1) the vocal cut runs on one deck only.
 * Each side ends as a straight cut; the listener's mix settings are left as they are.
 */
internal fun mixingHeld(): Boolean =
    ListenTogether.state.value.inParty || AppSettings.karaokeEnabled.value
