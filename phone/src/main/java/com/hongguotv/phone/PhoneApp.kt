package com.hongguotv.phone

import android.app.Application
import com.hongguotv.phone.core.OpenhongguoBridge

class PhoneApp : Application() {
    override fun onCreate() {
        super.onCreate()
        OpenhongguoBridge.init(this)
        AppLog.i("PhoneApp 启动 · openhongguo SDK")
    }
}
