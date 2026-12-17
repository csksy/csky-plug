package com.bikiniflix

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class BikiniFlixPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(BikiniFlixProvider())
    }
}
