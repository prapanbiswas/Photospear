package app.spherecam.stitcher

import android.app.ActivityManager
import android.content.Context
import app.spherecam.core.stitch.MemoryProfile

fun interface MemoryBudgetProvider {
    fun budgetMb(): Int
}

/**
 * Probes device available memory via [ActivityManager.MemoryInfo] and maps it to the
 * CONTRACT `presets` memory budget in MB.
 */
class MemoryProbe(
    context: Context
) : MemoryBudgetProvider {
    private val appContext = context.applicationContext

    fun availableMemoryBytes(): Long {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0L
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem
    }

    override fun budgetMb(): Int = MemoryProfile.budgetMb(availableMemoryBytes())
}
