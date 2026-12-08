package com.programmer

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class FilmHdCehennemiV2Plugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(FilmHdCehennemiV2())
    }
}
