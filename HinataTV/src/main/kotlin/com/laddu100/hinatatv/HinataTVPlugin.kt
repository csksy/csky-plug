package com.laddu100.hinatatv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class HinataTVPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(HinataTVProvider())
    }
}
