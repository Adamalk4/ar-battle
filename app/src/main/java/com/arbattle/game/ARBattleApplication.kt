package com.arbattle.game

import android.app.Application

/**
 * Application entry point.
 *
 * Intentionally empty: all managers are created per-activity because they hold
 * activity-scoped resources (camera, GL surface, lifecycle). Keeping this class free of
 * singletons avoids leaking an ARCore session across activity recreation.
 */
class ARBattleApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        // Crash-safe default: never let a background thread die silently in release.
        if (BuildConfig.DEBUG) {
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                android.util.Log.e("ARBattle", "Uncaught on ${thread.name}", throwable)
            }
        }
    }
}