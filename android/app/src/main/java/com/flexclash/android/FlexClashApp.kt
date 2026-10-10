package com.flexclash.android

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.flexclash.android.core.CoreBridge

class FlexClashApp : Application() {

    override fun onCreate() {
        super.onCreate()
        CoreBridge.initialize(this)

        // 进程级前后台感知：退到后台即断开网速 WebSocket，避免空转耗电与协程泄漏。
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) {
                    CoreBridge.setAppForeground(true)
                }

                override fun onStop(owner: LifecycleOwner) {
                    CoreBridge.setAppForeground(false)
                }
            },
        )
    }
}