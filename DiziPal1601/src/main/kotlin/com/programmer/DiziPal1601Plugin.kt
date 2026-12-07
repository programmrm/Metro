package com.programmer

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
class DiziPal1601Plugin: Plugin() {
    override fun load(context: Context) {
        registerMainAPI(DiziPal1601())
        registerExtractorAPI(DiziPal1601Player())
    }
}
