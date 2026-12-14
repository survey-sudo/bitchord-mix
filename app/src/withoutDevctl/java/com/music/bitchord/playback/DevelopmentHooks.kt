package com.music.bitchord.playback

import com.music.bitchord.playback.djmix.PairPreparer

/** Empty in every variant except devDebug; removed by release shrinking. */
internal object DevelopmentHooks {
    fun checkWriter(@Suppress("UNUSED_PARAMETER") session: Int) = Unit
    fun bind(@Suppress("UNUSED_PARAMETER") preparer: PairPreparer) = Unit
}
