package com.anisky

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeSkyPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeSkyProvider())
        registerExtractorAPI(Ravok())
        registerExtractorAPI(MegaPlay())
        registerExtractorAPI(AbyssPlayer())
    }
}
