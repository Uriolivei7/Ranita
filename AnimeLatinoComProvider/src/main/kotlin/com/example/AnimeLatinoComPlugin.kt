package com.example

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AnimeLatinoComPlugin : Plugin() {
    override fun load(context: Context) {
        Log.i("AnimeLatino", "BUILD v3 cargado - sin 'Ultimos capitulos', posters y nombres de episodio")
        registerMainAPI(AnimeLatinoComProvider())
    }
}
