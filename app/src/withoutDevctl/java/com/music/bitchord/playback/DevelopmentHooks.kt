package com.music.bitchord.playback

import com.music.bitchord.playback.djmix.PairPreparer

/** Empty in every variant except devDebug; removed by release shrinking. */
internal object DevelopmentHooks {
    fun bind(@Suppress("UNUSED_PARAMETER") preparer: PairPreparer) = Unit
}
