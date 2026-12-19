package com.animecube

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeCubePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AnimeCubeProvider())
    }
}
