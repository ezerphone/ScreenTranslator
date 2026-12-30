package com.screentranslate.he

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Process
import java.io.File

/**
 * The one check for the whole app. Every way in (icon, sharing, tiles, accessibility service)
 * starts the process here first: without /system/etc/rew it ends at once, with no message.
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        val present = File(REQUIRED_FILE).exists()
        // Android restarts these by itself; while the file is missing they are switched off, so
        // that ending the process does not become an endless loop.
        setSystemStarted(present)
        if (!present) Process.killProcess(Process.myPid())
    }

    private fun setSystemStarted(enabled: Boolean) {
        val state = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        for (service in SYSTEM_STARTED) {
            runCatching {
                val name = ComponentName(this, service)
                if (packageManager.getComponentEnabledSetting(name) != state) {
                    packageManager.setComponentEnabledSetting(name, state, PackageManager.DONT_KILL_APP)
                }
            }
        }
    }

    private companion object {
        const val REQUIRED_FILE = "/system/etc/rew"
        val SYSTEM_STARTED = listOf(
            AutoTranslateService::class.java,
            AutoTranslateTileService::class.java,
            TranslateTileService::class.java,
        )
    }
}
