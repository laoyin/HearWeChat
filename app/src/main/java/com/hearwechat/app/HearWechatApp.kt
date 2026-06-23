package com.hearwechat.app

import android.app.Application

class HearWechatApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: HearWechatApp
            private set
    }
}
