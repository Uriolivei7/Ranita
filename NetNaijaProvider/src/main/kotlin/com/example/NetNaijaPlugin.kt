package com.example

import android.content.Context
import android.util.Log
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.example.settings.SourceSettingsFragment

@CloudstreamPlugin
class NetNaijaPlugin : Plugin() {
    override fun load(context: Context) {
        Log.i("NetNaija", "BUILD v6 cargado - validacion adulta en busqueda")
        val api = NetNaija()
        registerMainAPI(api)
        api.warmUp()

        this.openSettings = { ctx ->
            (ctx as? androidx.appcompat.app.AppCompatActivity)?.let { activity ->
                SourceSettingsFragment().show(activity.supportFragmentManager, "NetNaijaSources")
            }
        }
    }
}
