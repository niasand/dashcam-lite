package com.niasand.dashcamlite

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.niasand.dashcamlite.log.AppLogStore
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.session.DashcamRuntime

class DashcamApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLogStore.install(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                DashcamLog.i("app", "回到前台")
            }

            override fun onStop(owner: LifecycleOwner) {
                DashcamLog.i("app", "进入后台")
                // 与原版 PlayActivity.onPause 一样：离开界面就恢复录像，连接先保持。
                if (DashcamRuntime.client != null) {
                    runCatching { DashcamRuntime.ensureRecording() }
                }
            }
        })
    }
}
