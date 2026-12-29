package app.com.tmlpocket.feature.launcher

import android.app.Application
import android.content.ComponentCallbacks2
import android.os.Process
import app.com.tmlpocket.feature.launcher.ui.clearWorkshopImageCache

class LauncherApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val process = if (android.os.Build.VERSION.SDK_INT >= 28) getProcessName()
            else java.io.File("/proc/self/cmdline").inputStream().bufferedReader().use { it.readText().substringBefore('\u0000') }
        if (process != packageName) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                runCatching { LauncherDiagnostics.record(this, thread, error) }
            } finally {
                if (previous != null) previous.uncaughtException(thread, error)
                else Process.killProcess(Process.myPid())
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            clearWorkshopImageCache()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        clearWorkshopImageCache()
    }
}
