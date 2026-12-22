package com.example.davgallery

import android.app.Application

class DavGalleryApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("davgallery_settings", MODE_PRIVATE)
        DavGalleryLog.init(this, prefs.getBoolean("logging_enabled", true))
    }
}
