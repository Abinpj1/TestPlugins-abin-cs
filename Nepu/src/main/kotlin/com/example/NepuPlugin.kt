package com.example

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NepuPlugin : Plugin() {
    override fun load(context: Context) {
        NepuProvider.appContext = context.applicationContext
        registerMainAPI(NepuProvider())
    }
}
