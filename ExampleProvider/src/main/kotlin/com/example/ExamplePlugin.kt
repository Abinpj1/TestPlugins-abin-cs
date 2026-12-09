package com.example

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class ExamplePlugin : Plugin() {
    override fun load(context: Context) {
        val appContext = context.applicationContext
        CinejoyProvider.appContext = appContext
        NepuProvider.appContext = appContext
        VidoraProvider.appContext = appContext
        registerMainAPI(CinejoyProvider())
        registerMainAPI(NepuProvider())
        registerMainAPI(PornhubProvider())
        registerMainAPI(FlixerProvider())
        registerMainAPI(VidoraProvider())
    }
}
