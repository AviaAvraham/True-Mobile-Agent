// Kotlin - app/MobileAgentApp.kt - Application entry owning the app-scoped container
package com.mobileagent.app

import android.app.Application
import android.content.Context

class MobileAgentApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.onCreate()
    }

    companion object {
        fun container(context: Context): AppContainer =
            (context.applicationContext as MobileAgentApp).container
    }
}
