package com.mae.reader

import androidx.appcompat.app.AppCompatDelegate
import androidx.multidex.MultiDexApplication

// MultiDexApplication: antes de Android 5 el runtime no carga varios .dex solo
class App : MultiDexApplication() {
    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)
    }
}
