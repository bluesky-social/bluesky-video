package expo.modules.blueskyvideo

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import androidx.media3.common.util.UnstableApi

internal const val LOG_TAG = "BlueskyVideo"

internal enum class DeviceTier(
    val jsName: String,
) {
    HIGH("high"),
    MID("mid"),
    LOW("low"),
    ;

    companion object {
        fun fromJs(name: String?): DeviceTier? = entries.firstOrNull { it.jsName == name }
    }
}

/** Ordered by severity, so `maxOf` picks the worst. */
internal enum class Pressure(
    val jsName: String,
) {
    NORMAL("normal"),
    ELEVATED("elevated"),
    CRITICAL("critical"),
    ;

    companion object {
        fun fromJs(name: String?): Pressure? = entries.firstOrNull { it.jsName == name }
    }
}

internal data class VideoBudget(
    /** Players with media loaded and paused, not counting the active one. */
    val prepared: Int,
    /** Preload manager entries without a player. */
    val prefetched: Int,
    /** How far ahead players buffer while they aren't playing. */
    val forwardBufferSeconds: Int,
    /** Cap on the variant a prepared player starts on, see `PlayerCache.capStartSize`. */
    val maxStartHeight: Int,
) {
    fun toMap(): Map<String, Any?> =
        mapOf(
            "prepared" to prepared,
            "prefetched" to prefetched,
            "forwardBufferSeconds" to forwardBufferSeconds,
            "maxStartHeight" to maxStartHeight,
        )
}

/**
 * Decides how many players and prefetches the device can afford: a static tier from RAM and
 * the media performance class, capped by dynamic pressure (memory, thermal, battery saver),
 * data saver, the hardware decoder's instance limit and decoder failures seen on this device.
 *
 * Main thread only.
 */
// Only ever holds the application context.
@SuppressLint("StaticFieldLeak")
@UnstableApi
internal object BudgetController {
    /** Pressure steps down one level after this long without a new signal. */
    private const val RECOVERY_STEP_MS = 30_000L

    /** Inactive players stop buffering after this much under pressure. */
    private const val MIN_FORWARD_BUFFER_SECONDS = 1

    private const val GIB = 1024L * 1024L * 1024L
    private const val PREFS_NAME = "expo.modules.blueskyvideo.preload"
    private const val LEARNED_KEY_PREFIX = "learnedMaxPrepared@"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var context: Context? = null

    private var measuredTier = DeviceTier.MID
    private var debugTier: DeviceTier? = null
    private var debugPressure: Pressure? = null

    /** From the hardware `video/avc` decoder's `maxSupportedInstances`, null if unknown. */
    private var decoderMaxPrepared: Int? = null

    var learnedMaxPrepared: Int? = null
        private set
    private var learnedKey: String? = null

    var isDataConstrained = false
        private set

    // Pressure from one-off signals (memory). Decays one level per RECOVERY_STEP_MS.
    private var signalPressure = Pressure.NORMAL
    private val signalReasons = linkedSetOf<String>()
    private var lastSignalAt = 0L
    private val recoveryRunnable = Runnable { stepDownPressure() }

    // Pressure from states that hold while they last.
    private var isThermalThrottled = false
    private var isPowerSaveMode = false

    val tier: DeviceTier
        get() = debugTier ?: measuredTier

    val pressure: Pressure
        get() =
            debugPressure ?: maxOf(
                signalPressure,
                if (isThermalThrottled || isPowerSaveMode) Pressure.ELEVATED else Pressure.NORMAL,
            )

    val pressureReasons: List<String>
        get() {
            if (debugPressure != null) {
                return listOf("debug-override")
            }
            val reasons = LinkedHashSet(signalReasons)
            if (isThermalThrottled) reasons.add("thermal")
            if (isPowerSaveMode) reasons.add("low-power")
            return reasons.toList()
        }

    var budget: VideoBudget = computeBudget()
        private set

    /** Called after the budget (or anything reported with it) changed. */
    var onChange: (() -> Unit)? = null

    /** Sends `onBudgetChange` to JS. Set by the module while it exists. */
    @Volatile
    var eventSink: ((Map<String, Any?>) -> Unit)? = null

    private var lastEvent: Map<String, Any?>? = null

    fun initialize(context: Context) {
        if (this.context != null) {
            return
        }
        val appContext = context.applicationContext
        this.context = appContext

        measuredTier = measureTier(appContext)
        isDataConstrained = SystemSignals.isDataConstrained(appContext)
        SystemSignals.register(appContext)

        // MediaCodecList and SharedPreferences both hit the disk / binder; keep them off main.
        Thread({
            val decoderCap = measureDecoderMaxPrepared()
            val (key, learned) = readLearnedCap(appContext)
            mainHandler.post {
                decoderMaxPrepared = decoderCap
                learnedKey = key
                learnedMaxPrepared = learned?.let { minOf(it, learnedMaxPrepared ?: Int.MAX_VALUE) }
                update("startup")
            }
        }, "BlueskyVideoBudget").start()

        Log.d(LOG_TAG, "budget: tier=${measuredTier.jsName}, dataConstrained=$isDataConstrained")
        update("startup")
    }

    fun setDebugOverrides(
        tier: DeviceTier?,
        pressure: Pressure?,
    ) {
        debugTier = tier
        debugPressure = pressure
        update("debug overrides")
    }

    // Pressure signals

    /** A one-off signal, e.g. a trim memory callback. */
    fun signal(
        level: Pressure,
        reason: String,
    ) {
        lastSignalAt = SystemClock.uptimeMillis()
        if (level > signalPressure) {
            signalPressure = level
        }
        signalReasons.add(reason)
        mainHandler.removeCallbacks(recoveryRunnable)
        mainHandler.postDelayed(recoveryRunnable, RECOVERY_STEP_MS)
        update(reason)
    }

    fun setThermalThrottled(throttled: Boolean) {
        if (throttled == isThermalThrottled) {
            return
        }
        isThermalThrottled = throttled
        if (throttled) {
            update("thermal")
        } else {
            // Recover gradually like the other signals, rather than jumping back to normal.
            signal(Pressure.ELEVATED, "thermal")
        }
    }

    fun setPowerSaveMode(enabled: Boolean) {
        if (enabled == isPowerSaveMode) {
            return
        }
        isPowerSaveMode = enabled
        if (enabled) {
            update("low-power")
        } else {
            signal(Pressure.ELEVATED, "low-power")
        }
    }

    fun setDataConstrained(constrained: Boolean) {
        if (constrained == isDataConstrained) {
            return
        }
        isDataConstrained = constrained
        update("data saver")
    }

    private fun stepDownPressure() {
        val elapsed = SystemClock.uptimeMillis() - lastSignalAt
        if (elapsed < RECOVERY_STEP_MS) {
            mainHandler.postDelayed(recoveryRunnable, RECOVERY_STEP_MS - elapsed)
            return
        }
        signalPressure =
            when (signalPressure) {
                Pressure.CRITICAL -> Pressure.ELEVATED
                else -> Pressure.NORMAL
            }
        if (signalPressure == Pressure.NORMAL) {
            signalReasons.clear()
        } else {
            lastSignalAt = SystemClock.uptimeMillis()
            mainHandler.postDelayed(recoveryRunnable, RECOVERY_STEP_MS)
        }
        update("recovery")
    }

    // Decoder failures

    /**
     * A prepared (not active) player failed to set up its decoder, so the device can't hold as
     * many players as we thought. Remembered per app version, since an update might change how
     * many decoders we use.
     */
    fun recordDecoderFailure(preparedCountAtFailure: Int) {
        val cap = maxOf(0, preparedCountAtFailure - 1)
        val learned = minOf(cap, learnedMaxPrepared ?: Int.MAX_VALUE)
        if (learned == learnedMaxPrepared) {
            return
        }
        learnedMaxPrepared = learned
        Log.d(LOG_TAG, "decoder failure with $preparedCountAtFailure prepared, learnedMaxPrepared=$learned")
        val context = this.context
        val key = learnedKey
        if (context != null && key != null) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit { putInt(key, learned) }
        }
        update("decoder failure")
    }

    // State

    fun eventBody(): Map<String, Any?> =
        mapOf(
            "tier" to tier.jsName,
            "pressure" to pressure.jsName,
            "pressureReasons" to pressureReasons,
            "budget" to budget.toMap(),
            "learnedMaxPrepared" to learnedMaxPrepared,
        )

    private fun update(cause: String) {
        budget = computeBudget()
        val event = eventBody()
        if (event == lastEvent) {
            return
        }
        lastEvent = event
        Log.d(
            LOG_TAG,
            "budget ($cause): tier=${tier.jsName} pressure=${pressure.jsName} " +
                "reasons=$pressureReasons $budget learned=$learnedMaxPrepared " +
                "decoderCap=$decoderMaxPrepared dataConstrained=$isDataConstrained",
        )
        onChange?.invoke()
        eventSink?.invoke(event)
    }

    private fun computeBudget(): VideoBudget {
        var prepared: Int
        var prefetched: Int
        var forwardBuffer: Int
        var maxStartHeight: Int
        when (tier) {
            DeviceTier.HIGH -> {
                prepared = 2
                prefetched = 3
                forwardBuffer = 4
                maxStartHeight = 1080
            }
            DeviceTier.MID -> {
                prepared = 1
                prefetched = 2
                forwardBuffer = 3
                maxStartHeight = 720
            }
            DeviceTier.LOW -> {
                prepared = 0
                prefetched = 1
                forwardBuffer = 2
                maxStartHeight = 480
            }
        }

        when (pressure) {
            Pressure.NORMAL -> {}
            Pressure.ELEVATED -> {
                prepared = minOf(prepared, 1)
                prefetched = minOf(prefetched, 1)
                forwardBuffer = MIN_FORWARD_BUFFER_SECONDS
            }
            Pressure.CRITICAL -> {
                prepared = 0
                prefetched = 0
                forwardBuffer = MIN_FORWARD_BUFFER_SECONDS
            }
        }

        if (isDataConstrained) {
            prepared = minOf(prepared, 1)
            prefetched = 0
            maxStartHeight = minOf(maxStartHeight, 480)
        }

        learnedMaxPrepared?.let { prepared = minOf(prepared, it) }
        decoderMaxPrepared?.let { prepared = minOf(prepared, it) }

        return VideoBudget(prepared, prefetched, forwardBuffer, maxStartHeight)
    }

    // Measurement

    private fun measureTier(context: Context): DeviceTier {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memoryInfo)
        val totalMem = memoryInfo.totalMem
        val performanceClass =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.VERSION.MEDIA_PERFORMANCE_CLASS else 0

        val tier =
            when {
                activityManager?.isLowRamDevice == true || totalMem <= 3 * GIB -> DeviceTier.LOW
                totalMem <= 6 * GIB || performanceClass == 0 -> DeviceTier.MID
                else -> DeviceTier.HIGH
            }
        Log.d(LOG_TAG, "tier: totalMem=${totalMem / (1024 * 1024)}MB performanceClass=$performanceClass -> ${tier.jsName}")
        return tier
    }

    /**
     * Each prepared player holds a decoder, as does the active one, and other apps or the system
     * may need one more. So `prepared + 1 <= maxInstances - 1`.
     */
    private fun measureDecoderMaxPrepared(): Int? =
        try {
            val decoder =
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any { it.equals("video/avc", ignoreCase = true) } &&
                        isHardwareCodec(info)
                }
            decoder?.let {
                val maxInstances = it.getCapabilitiesForType("video/avc").maxSupportedInstances
                Log.d(LOG_TAG, "decoder: ${it.name} maxSupportedInstances=$maxInstances")
                maxOf(0, maxInstances - 2)
            }
        } catch (e: Exception) {
            Log.d(LOG_TAG, "decoder: failed to query codecs", e)
            null
        }

    private fun isHardwareCodec(info: android.media.MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return !info.isSoftwareOnly && !info.isAlias
        }
        val name = info.name.lowercase()
        return !name.startsWith("omx.google.") && !name.startsWith("c2.android.") && !name.contains(".sw.")
    }

    private fun readLearnedCap(context: Context): Pair<String?, Int?> =
        try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            val versionCode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    packageInfo.longVersionCode
                } else {
                    @Suppress("DEPRECATION")
                    packageInfo.versionCode.toLong()
                }
            val key = "$LEARNED_KEY_PREFIX${packageInfo.versionName}($versionCode)"
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            // Learned caps from other versions don't apply any more.
            val stale = prefs.all.keys.filter { it.startsWith(LEARNED_KEY_PREFIX) && it != key }
            if (stale.isNotEmpty()) {
                prefs.edit { stale.forEach { remove(it) } }
            }
            key to (if (prefs.contains(key)) prefs.getInt(key, 0) else null)
        } catch (e: PackageManager.NameNotFoundException) {
            null to null
        }
}
