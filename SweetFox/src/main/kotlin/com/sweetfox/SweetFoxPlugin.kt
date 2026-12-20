package com.sweetfox

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class SweetFoxPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(SweetFoxProvider())
    }
}
