package com.example

import android.util.Log
import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ReanimePlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(ReanimeProvider())
    }
}
