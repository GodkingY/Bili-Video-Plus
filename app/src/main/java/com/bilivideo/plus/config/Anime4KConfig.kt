package com.bilivideo.plus.config

import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import java.io.File
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

enum class InterpolationMode(val label: String) {
    REALTIME("SmoothMotion"),
    MPVRX("mpvRx"),
    LSFG("LSFG");

    companion object {
        val DEFAULT = MPVRX

        fun fromName(name: String?) = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

data class InterpolationMultipliers(
    val smoothMotion: Int = 0,
    val mpvRx: Int = 0,
    val lsfg: Int = 0,
) {
    operator fun get(mode: InterpolationMode) = when (mode) {
        InterpolationMode.REALTIME -> smoothMotion
        InterpolationMode.MPVRX -> mpvRx
        InterpolationMode.LSFG -> lsfg
    }

    fun with(mode: InterpolationMode, multiplier: Int) = when (mode) {
        InterpolationMode.REALTIME -> copy(smoothMotion = multiplier)
        InterpolationMode.MPVRX -> copy(mpvRx = multiplier)
        InterpolationMode.LSFG -> copy(lsfg = multiplier)
    }

    fun encode() = "$smoothMotion,$mpvRx,$lsfg"

    companion object {
        val fixedRange = 2..8

        private fun parse(value: String?) = value?.toIntOrNull()?.takeIf { it in fixedRange } ?: 0

        fun decode(value: String?, legacyLsfg: String?): InterpolationMultipliers {
            if (value == null) return InterpolationMultipliers(lsfg = parse(legacyLsfg?.substringBefore(',')))
            val fields = value.split(',')
            return InterpolationMultipliers(parse(fields.getOrNull(0)), parse(fields.getOrNull(1)), parse(fields.getOrNull(2)))
        }
    }
}

data class Anime4KState(
    val mode: SuperResolutionMode = SuperResolutionMode.OFF,
    val quality: SuperResolutionQuality = SuperResolutionQuality.BALANCED,
    val targetResolution: TargetResolution = TargetResolution.SCREEN,
    val lastMode: SuperResolutionMode = SuperResolutionMode.OFF,
    val lastQuality: SuperResolutionQuality = SuperResolutionQuality.BALANCED,
    val remember: Boolean = false,
    val darken: Boolean = false,
    val thin: Boolean = false,
    val deblur: Boolean = false,
    val landscapeOnly: Boolean = false,
    val frameRate: FrameRate = FrameRate.OFF,
    val interpolationMode: InterpolationMode = InterpolationMode.DEFAULT,
    val lsfg: LsfgOptions = LsfgOptions(),
    val interpolationMultipliers: InterpolationMultipliers = InterpolationMultipliers(),
    val lastFrameRate: FrameRate = FrameRate.OFF,
    val lastInterpolationMode: InterpolationMode = InterpolationMode.DEFAULT,
) {
    fun shaderChain(): List<String> =
        Anime4KChainBuilder.buildChain(mode, quality, darken = darken, thin = thin, deblur = deblur)

    fun allowsProcessing(isLandscape: Boolean) = !landscapeOnly || isLandscape

    val fixedMultiplier get() = interpolationMultipliers[interpolationMode]

    fun effectiveFrameRate(isLandscape: Boolean) =
        if (allowsProcessing(isLandscape)) frameRate else FrameRate.OFF

    internal fun resetPlaybackModes() = copy(
        mode = SuperResolutionMode.OFF,
        quality = SuperResolutionQuality.BALANCED,
        frameRate = FrameRate.OFF,
        interpolationMode = InterpolationMode.DEFAULT,
    )
}

/**
 * Cross-process persistent config store for Bilibili main process & :ijkservice.
 * Stores settings inside Bilibili's own app filesDir so both processes share exact state
 * without needing world-readable files or SELinux workarounds, plus Broadcast sync for instant updates.
 */
object Anime4KConfig {
    private const val FILE_NAME = "bilianime4k_config.properties"
    const val ACTION_CONFIG_CHANGED = "com.bilivideo.plus.ACTION_CONFIG_CHANGED"

    @Volatile
    var state: Anime4KState = Anime4KState()
        private set

    @Volatile
    var isLandscape: Boolean = false
        private set

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var receiverRegistered = false

    private val listeners = CopyOnWriteArrayList<(Anime4KState) -> Unit>()

    private val displayCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val landscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (isLandscape == landscape) return
            isLandscape = landscape
            if (state.landscapeOnly) notifyListeners()
        }

        override fun onLowMemory() = Unit
    }

    fun init(app: Application) {
        if (appContext == null) {
            isLandscape = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            app.registerComponentCallbacks(displayCallbacks)
        }
        appContext = app
        loadFromDisk(app)
        registerReceiverIfNeeded(app)
    }

    fun addListener(listener: (Anime4KState) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Anime4KState) -> Unit) {
        listeners.remove(listener)
    }

    fun setMode(mode: SuperResolutionMode) {
        update { it.copy(mode = mode, lastMode = mode) }
    }

    fun setFrameRate(rate: FrameRate) {
        update { it.copy(frameRate = rate, lastFrameRate = rate) }
    }

    fun setInterpolationMode(mode: InterpolationMode) {
        update { it.copy(interpolationMode = mode, lastInterpolationMode = mode) }
    }

    fun setLsfgOptions(change: (LsfgOptions) -> LsfgOptions) {
        update { it.copy(lsfg = change(it.lsfg)) }
    }

    fun setInterpolationMultiplier(multiplier: Int) {
        require(multiplier == 0 || multiplier in InterpolationMultipliers.fixedRange)
        update {
            val rate = if (multiplier != 0 && it.frameRate == FrameRate.OFF) FrameRate.FPS_60 else it.frameRate
            it.copy(
                interpolationMultipliers = it.interpolationMultipliers.with(it.interpolationMode, multiplier),
                frameRate = rate,
                lastFrameRate = rate,
            )
        }
    }

    fun setQuality(quality: SuperResolutionQuality) {
        update { it.copy(quality = quality, lastQuality = quality) }
    }

    fun setTargetResolution(target: TargetResolution) {
        update { it.copy(targetResolution = target) }
    }

    fun setDarken(darken: Boolean) {
        update { it.copy(darken = darken) }
    }

    fun setThin(thin: Boolean) {
        update { it.copy(thin = thin) }
    }

    fun setDeblur(deblur: Boolean) {
        update { it.copy(deblur = deblur) }
    }

    fun setRemember(remember: Boolean) {
        update {
            if (remember) {
                it.copy(
                    remember = true,
                    mode = it.lastMode,
                    quality = it.lastQuality,
                    frameRate = it.lastFrameRate,
                    interpolationMode = it.lastInterpolationMode,
                )
            } else {
                it.copy(remember = false).resetPlaybackModes()
            }
        }
    }

    fun setLandscapeOnly(landscapeOnly: Boolean) {
        update { it.copy(landscapeOnly = landscapeOnly) }
    }

    /** Reset session selections in all player processes when memory is disabled. */
    fun onEnterPlayer() {
        update { if (it.remember) it else it.resetPlaybackModes() }
    }

    private fun update(transform: (Anime4KState) -> Anime4KState) {
        val next = transform(state)
        if (next == state) return
        state = next
        appContext?.let { ctx ->
            saveToDisk(ctx, next)
            broadcastUpdate(ctx, next)
        }
        notifyListeners()
    }

    private fun notifyListeners() {
        val snapshot = state
        for (l in listeners) {
            try {
                l(snapshot)
            } catch (_: Throwable) {
            }
        }
    }

    private fun loadFromDisk(context: Context) {
        try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return
            val props = Properties()
            file.inputStream().use { props.load(it) }

            val lastMode = SuperResolutionMode.byId(props.getProperty("last_mode"))
            val lastQuality = SuperResolutionQuality.fromIndex(
                props.getProperty("last_quality")?.toIntOrNull() ?: SuperResolutionQuality.BALANCED.ordinal
            )
            val remember = props.getProperty("remember")?.toBooleanStrictOrNull() ?: false
            val targetRes = TargetResolution.byId(props.getProperty("target_resolution"))
            val darken = props.getProperty("darken")?.toBooleanStrictOrNull() ?: false
            val thin = props.getProperty("thin")?.toBooleanStrictOrNull() ?: false
            val deblur = props.getProperty("deblur")?.toBooleanStrictOrNull() ?: false
            val landscapeOnly = props.getProperty("landscape_only")?.toBooleanStrictOrNull() ?: false

            val rate = FrameRate.fromFps(props.getProperty("frame_rate")?.toIntOrNull() ?: 0)
            val interpolation = InterpolationMode.fromName(props.getProperty("interpolation_mode"))
            val lsfgOptions = props.getProperty("lsfg_options")
            val saved = Anime4KState(
                mode = SuperResolutionMode.byId(props.getProperty("mode") ?: lastMode.id),
                quality = SuperResolutionQuality.fromIndex(
                    props.getProperty("quality")?.toIntOrNull() ?: lastQuality.ordinal
                ),
                targetResolution = targetRes,
                lastMode = lastMode,
                lastQuality = lastQuality,
                remember = remember,
                darken = darken,
                thin = thin,
                deblur = deblur,
                landscapeOnly = landscapeOnly,
                frameRate = rate,
                interpolationMode = interpolation,
                lsfg = LsfgOptions.decode(lsfgOptions),
                interpolationMultipliers = InterpolationMultipliers.decode(props.getProperty("interpolation_multipliers"), lsfgOptions),
                lastFrameRate = props.getProperty("last_frame_rate")?.toIntOrNull()?.let(FrameRate::fromFps) ?: rate,
                lastInterpolationMode = props.getProperty("last_interpolation_mode")
                    ?.let(InterpolationMode::fromName) ?: interpolation,
            )
            state = if (remember) saved else saved.resetPlaybackModes()
        } catch (_: Throwable) {
        }
    }

    private fun saveToDisk(context: Context, s: Anime4KState) {
        try {
            val props = Properties().apply {
                setProperty("mode", s.mode.id)
                setProperty("quality", s.quality.ordinal.toString())
                setProperty("target_resolution", s.targetResolution.id)
                setProperty("last_mode", s.lastMode.id)
                setProperty("last_quality", s.lastQuality.ordinal.toString())
                setProperty("remember", s.remember.toString())
                setProperty("darken", s.darken.toString())
                setProperty("thin", s.thin.toString())
                setProperty("deblur", s.deblur.toString())
                setProperty("landscape_only", s.landscapeOnly.toString())
                setProperty("frame_rate", s.frameRate.fps.toString())
                setProperty("interpolation_mode", s.interpolationMode.name)
                setProperty("lsfg_options", s.lsfg.encode())
                setProperty("interpolation_multipliers", s.interpolationMultipliers.encode())
                setProperty("last_frame_rate", s.lastFrameRate.fps.toString())
                setProperty("last_interpolation_mode", s.lastInterpolationMode.name)
            }
            val file = File(context.filesDir, FILE_NAME)
            file.outputStream().use { props.store(it, "BiliAnime4K") }
        } catch (_: Throwable) {
        }
    }

    private fun broadcastUpdate(context: Context, s: Anime4KState) {
        try {
            val intent = Intent(ACTION_CONFIG_CHANGED).apply {
                setPackage(context.packageName)
                putExtra("mode", s.mode.id)
                putExtra("quality", s.quality.ordinal)
                putExtra("target_resolution", s.targetResolution.id)
                putExtra("last_mode", s.lastMode.id)
                putExtra("last_quality", s.lastQuality.ordinal)
                putExtra("remember", s.remember)
                putExtra("darken", s.darken)
                putExtra("thin", s.thin)
                putExtra("deblur", s.deblur)
                putExtra("landscape_only", s.landscapeOnly)
                putExtra("frame_rate", s.frameRate.fps)
                putExtra("interpolation_mode", s.interpolationMode.name)
                putExtra("lsfg_options", s.lsfg.encode())
                putExtra("interpolation_multipliers", s.interpolationMultipliers.encode())
                putExtra("last_frame_rate", s.lastFrameRate.fps)
                putExtra("last_interpolation_mode", s.lastInterpolationMode.name)
            }
            context.sendBroadcast(intent)
        } catch (_: Throwable) {
        }
    }

    private fun registerReceiverIfNeeded(context: Context) {
        if (receiverRegistered) return
        receiverRegistered = true
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_CONFIG_CHANGED) return
                    val rate = FrameRate.fromFps(intent.getIntExtra("frame_rate", 0))
                    val interpolation = InterpolationMode.fromName(intent.getStringExtra("interpolation_mode"))
                    val lsfgOptions = intent.getStringExtra("lsfg_options")
                    val next = Anime4KState(
                        mode = SuperResolutionMode.byId(intent.getStringExtra("mode")),
                        quality = SuperResolutionQuality.fromIndex(intent.getIntExtra("quality", 1)),
                        targetResolution = TargetResolution.byId(intent.getStringExtra("target_resolution")),
                        lastMode = SuperResolutionMode.byId(intent.getStringExtra("last_mode")),
                        lastQuality = SuperResolutionQuality.fromIndex(intent.getIntExtra("last_quality", 1)),
                        remember = intent.getBooleanExtra("remember", false),
                        darken = intent.getBooleanExtra("darken", false),
                        thin = intent.getBooleanExtra("thin", false),
                        deblur = intent.getBooleanExtra("deblur", false),
                        landscapeOnly = intent.getBooleanExtra("landscape_only", false),
                        frameRate = rate,
                        interpolationMode = interpolation,
                        lsfg = LsfgOptions.decode(lsfgOptions),
                        interpolationMultipliers = InterpolationMultipliers.decode(intent.getStringExtra("interpolation_multipliers"), lsfgOptions),
                        lastFrameRate = FrameRate.fromFps(intent.getIntExtra("last_frame_rate", rate.fps)),
                        lastInterpolationMode = intent.getStringExtra("last_interpolation_mode")
                            ?.let(InterpolationMode::fromName) ?: interpolation,
                    )
                    if (next != state) {
                        state = next
                        notifyListeners()
                    }
                }
            }
            val filter = IntentFilter(ACTION_CONFIG_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(receiver, filter)
            }
        } catch (_: Throwable) {
        }
    }
}
