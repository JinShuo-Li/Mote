package com.dotagent.dot

import android.app.Application
import android.content.Context

class DotApplication : Application() {
    lateinit var runtime: DotRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = DotRuntime(this)
    }
}

val Context.dotRuntime: DotRuntime
    get() = (applicationContext as DotApplication).runtime
