package com.tether.controller

import android.app.Application
import android.util.Log

/**
 * 进程级单例容器。
 *
 * IdentityManager 需要跨 Activity 生命周期存活（旋转屏幕、进入画面页都不应断开监听），
 * 因此绑定到 Application，而不是某一个 Activity。
 */
class TetherApp : Application() {

    lateinit var identityManager: IdentityManager
        private set

    override fun onCreate() {
        super.onCreate()
        identityManager = IdentityManager(this)
        identityManager.start()
        CommandExecutor.init(this)
        Log.d(TAG, "Tether 启动，本机码 ${identityManager.machineCode}")
    }

    companion object {
        private const val TAG = "TetherApp"
    }
}
