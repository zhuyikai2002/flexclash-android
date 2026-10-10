package com.flexclash.android

import android.app.Application
import com.flexclash.android.core.CoreBridge

class FlexClashApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CoreBridge.initialize(this)
    }
}