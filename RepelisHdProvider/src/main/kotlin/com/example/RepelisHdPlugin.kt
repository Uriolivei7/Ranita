package com.example

import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context
import android.util.Log

@CloudstreamPlugin
class RepelisHdPlugin : Plugin() {
    override fun load(context: Context) {
        Log.i("RepelisHD", "BUILD v6 cargado - series: VideoObject.embedUrl + /api/folgen por temporada")
        registerMainAPI(RepelisHdProvider())
    }
}
