package com.snagly.browser

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Prefs.init(this)
        Browser.init(this)
        PageResolver.init(this)
        DownloadCenter.init(this)
    }
}
