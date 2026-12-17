package com.kototv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KotoPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KotoProvider())
    }
}
