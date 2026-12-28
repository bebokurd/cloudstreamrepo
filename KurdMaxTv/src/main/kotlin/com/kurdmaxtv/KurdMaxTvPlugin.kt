package com.kurdmaxtv

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KurdMaxTvPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(KurdMaxTvProvider())
    }
}
