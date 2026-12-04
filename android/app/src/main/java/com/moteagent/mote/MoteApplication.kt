package com.moteagent.mote

import android.app.Application
import android.content.Context

class MoteApplication : Application() {
    lateinit var runtime: MoteRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = MoteRuntime(this)
    }
}

val Context.moteRuntime: MoteRuntime
    get() = (applicationContext as MoteApplication).runtime
