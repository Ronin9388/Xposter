package com.queueposter.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences

/** Holds the few long-lived objects. Everything else is created from here so the UI and the service share one copy. */
class App : Application() {
    lateinit var prefs: SharedPreferences
        private set
    lateinit var store: Store
        private set

    val http by lazy { Http(this) }
    val updater by lazy { Updater(this) }
    val tabs by lazy { Tabs(this) }
    val hub by lazy { Hub(this) }

    var keepAlive: Boolean
        get() = prefs.getBoolean("keepAlive", true)
        set(v) = prefs.edit().putBoolean("keepAlive", v).apply()

    var autoCheck: Boolean
        get() = prefs.getBoolean("autoCheck", true)
        set(v) = prefs.edit().putBoolean("autoCheck", v).apply()

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("qp", Context.MODE_PRIVATE)
        store = Store(this)
        updater.init()
    }
}
