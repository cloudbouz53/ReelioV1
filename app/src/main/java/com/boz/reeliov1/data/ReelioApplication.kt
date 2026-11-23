package com.boz.reeliov1.data

import android.app.Application
import com.boz.reeliov1.data.startup.AndroidCloudStartup

class ReelioApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Production start-up coordinator. Installs itself only when a Firebase project is
        // configured and this build was explicitly authorised for production activation;
        // otherwise this is a no-op and no Firebase SDK is initialised.
        AndroidCloudStartup.install(this)
    }
}
