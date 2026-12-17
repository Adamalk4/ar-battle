package com.arbattle.game.core

import android.util.Log

/**
 * Thin logging facade.
 *
 * Every call is gated on [AppConfig.ENABLE_DEBUG_LOGS] so release builds do not pay the
 * string-concatenation cost on the render or pose-broadcast path.
 */
object Logx {

    fun d(scope: String, message: String) {
        if (AppConfig.ENABLE_DEBUG_LOGS) Log.d(AppConfig.TAG, "[$scope] $message")
    }

    fun i(scope: String, message: String) {
        Log.i(AppConfig.TAG, "[$scope] $message")
    }

    fun w(scope: String, message: String, throwable: Throwable? = null) {
        Log.w(AppConfig.TAG, "[$scope] $message", throwable)
    }

    fun e(scope: String, message: String, throwable: Throwable? = null) {
        Log.e(AppConfig.TAG, "[$scope] $message", throwable)
    }
}