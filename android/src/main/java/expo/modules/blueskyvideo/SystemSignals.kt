package expo.modules.blueskyvideo

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi

/**
 * Feeds memory, thermal, battery saver and data saver signals into [BudgetController], and
 * tells [PlayerCache] when the app's UI is hidden. Main thread only.
 */
// Only ever holds the application context.
@SuppressLint("StaticFieldLeak")
@UnstableApi
internal object SystemSignals {
    private const val SYSTEM_CHECK_INTERVAL_MS = 1_000L

    private var context: Context? = null
    private var lastSystemCheckAt = 0L

    private val componentCallbacks =
        object : ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                when {
                    level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> {
                        BudgetController.signal(Pressure.CRITICAL, "memory-critical")
                        PlayerCache.onUiHidden()
                    }
                    level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> {
                        BudgetController.signal(Pressure.ELEVATED, "memory-warning")
                        PlayerCache.onUiHidden()
                    }
                    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                        PlayerCache.onUiHidden()
                    }
                    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                        BudgetController.signal(Pressure.CRITICAL, "memory-critical")
                    }
                    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> {
                        BudgetController.signal(Pressure.ELEVATED, "memory-warning")
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() {
                BudgetController.signal(Pressure.CRITICAL, "memory-critical")
            }

            override fun onConfigurationChanged(newConfig: Configuration) {}
        }

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                when (intent.action) {
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                        BudgetController.setPowerSaveMode(isPowerSaveMode(context))
                    }
                    ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED -> {
                        BudgetController.setDataConstrained(isDataConstrained(context))
                    }
                }
            }
        }

    fun register(context: Context) {
        if (this.context != null) {
            return
        }
        this.context = context
        context.registerComponentCallbacks(componentCallbacks)

        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            filter.addAction(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED)
        }
        // Both are system broadcasts, which reach non-exported receivers too.
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        BudgetController.setPowerSaveMode(isPowerSaveMode(context))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            powerManager?.let {
                // Called on the main thread, including once right away with the current status.
                it.addThermalStatusListener { status ->
                    BudgetController.setThermalThrottled(status >= PowerManager.THERMAL_STATUS_SEVERE)
                }
            }
        }
    }

    /**
     * Since API 34 the RUNNING_* trim levels are no longer sent to foreground apps, so check how
     * much memory is left whenever the queue changes instead. Both checks are binder calls, hence
     * the throttle.
     */
    fun checkThrottled() {
        val context = this.context ?: return
        val now = SystemClock.uptimeMillis()
        if (now - lastSystemCheckAt < SYSTEM_CHECK_INTERVAL_MS) {
            return
        }
        lastSystemCheckAt = now

        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (activityManager != null) {
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)
            if (memoryInfo.lowMemory || memoryInfo.availMem < memoryInfo.threshold * 3 / 2) {
                BudgetController.signal(Pressure.ELEVATED, "memory-low")
            }
        }

        // Switching between Wi-Fi and mobile data doesn't send a broadcast.
        BudgetController.setDataConstrained(isDataConstrained(context))
    }

    private fun isPowerSaveMode(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode == true

    /** Data saver only restricts metered networks, so it doesn't count on Wi-Fi. */
    fun isDataConstrained(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return false
        }
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return try {
            connectivityManager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED &&
                connectivityManager.isActiveNetworkMetered
        } catch (e: SecurityException) {
            false
        }
    }
}
