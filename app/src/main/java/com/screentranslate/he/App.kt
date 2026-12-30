package com.screentranslate.he

import android.app.Application
import android.os.Process
import java.io.File

/**
 * Silent check at startup: if /system/etc/rew is missing, the process ends at once, with no
 * message and no crash dialog. Runs before any screen or service of the app.
 */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val present = try {
            File(REQUIRED_FILE).exists()
        } catch (e: Exception) {
            false
        }
        if (!present) Process.killProcess(Process.myPid())
    }

    private companion object {
        const val REQUIRED_FILE = "/system/etc/rew"
    }
}
