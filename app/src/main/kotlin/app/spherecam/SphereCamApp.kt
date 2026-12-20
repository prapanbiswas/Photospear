package app.spherecam

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.StrictMode

private const val STITCHER_PROCESS_SUFFIX = ":stitcher"

class SphereCamApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // Isolated :stitcher process must not initialize main-app container or UI state.
        if (currentProcessName().endsWith(STITCHER_PROCESS_SUFFIX)) {
            return
        }
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectAll()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectActivityLeaks()
                    .penaltyLog()
                    .build()
            )
        }
        container = AppContainer(applicationContext).apply {
            launchStartupMaintenance()
        }
    }

    private fun currentProcessName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return getProcessName().orEmpty()
        }
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        return am?.runningAppProcesses
            ?.firstOrNull { it.pid == pid }
            ?.processName
            .orEmpty()
    }
}
