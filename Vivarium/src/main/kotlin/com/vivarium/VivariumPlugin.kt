package com.vivarium

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class VivariumPlugin : Plugin() {
    override fun load(context: Context) {
        VivariumProvider.context = context
        registerMainAPI(VivariumProvider())
    }
}
