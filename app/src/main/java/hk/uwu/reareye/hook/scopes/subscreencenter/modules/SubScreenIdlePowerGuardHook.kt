package hk.uwu.reareye.hook.scopes.subscreencenter.modules

import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.View
import com.highcapable.kavaref.KavaRef.Companion.resolve
import hk.uwu.reareye.hook.support.YLog
import hk.uwu.reareye.hook.support.hookAppInfo
import hk.uwu.reareye.hook.support.hookPrefs
import hk.uwu.reareye.hook.support.hookSystemContext
import hk.uwu.reareye.hook.utils.createDexKitCacheBridge
import hk.uwu.reareye.hook.utils.resolveDexKitClassValue
import hk.uwu.reareye.hook.utils.resolveHookPackageVersionCode
import hk.uwu.reareye.ui.config.ConfigKeys
import hk.uwu.roxyhook.PackageScope
import hk.uwu.roxyhook.RoxyHooker
import org.luckypray.dexkit.DexKitCacheBridge
import org.luckypray.dexkit.annotations.DexKitExperimentalApi
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.Optional
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 背屏熄屏 / AOD 低功耗守护模块：
 * 1. 通过 DisplayManager.DisplayListener 事件驱动监听副屏物理显示状态（零轮询）。
 * 2. 副屏进入 STATE_OFF 或 STATE_DOZE / STATE_DOZE_SUSPEND 时，可靠暂停副屏视频壁纸播放器，
 *    并兜底暂停底层 MediaPlayer，拦截期间的意外起播；副屏回到 STATE_ON 时自动无缝恢复。
 * 3. 副屏处于 STATE_OFF（物理黑屏）时，通过 ScreenElementRoot.selfPause() 挂起副屏 MamlView
 *    渲染循环，彻底消除熄屏后台 60 FPS 空渲染；离开 STATE_OFF 时立即 selfResume()。
 * 4. 副屏处于 STATE_DOZE / STATE_DOZE_SUSPEND 稳定后，将副屏 MAML 空转刷新间隔限制到 >= 1000ms，
 *    保留时钟与通知的即时刷新能力，同时避免 60 FPS 无效重绘。
 * 5. 严格按 View / Context 所属 Display 过滤，绝不误伤主屏（Display 0）的壁纸预览与编辑页面。
 */
@OptIn(DexKitExperimentalApi::class)
class SubScreenIdlePowerGuardHook : RoxyHooker() {
    companion object {
        private const val TAG = "REAREye-SubScreenIdlePowerGuard"
        private const val TEXTURE_VIDEO_VIEW_CLASS_CACHE_KEY = "SSC_TEXTURE_VIDEO_VIEW_CLASS"
        private const val BASE_VIDEO_VIEW_CLASS_CACHE_KEY = "SSC_BASE_VIDEO_VIEW_CLASS"
        private const val SURFACE_VIDEO_VIEW_CLASS_CACHE_KEY = "SSC_SURFACE_VIDEO_VIEW_CLASS"
        private const val MAML_VIEW_CLASS = "com.miui.maml.component.MamlView"
        private const val RENDERER_CONTROLLER_CLASS = "com.miui.maml.RendererController"
        private const val SUBSCREEN_LAUNCHER_CLASS = "com.xiaomi.subscreencenter.SubScreenLauncher"

        private const val STATE_PLAYING = 3
        private const val STATE_PAUSED = 4
        private const val DOZE_THROTTLE_GRACE_MS = 2500L
        private const val DOZE_MIN_FRAME_INTERVAL_MS = 1000L
    }

    private enum class RearScreenState {
        ACTIVE,
        DOZE,
        OFF,
    }

    private data class VideoGuardState(
        var resumeWhenActive: Boolean = false,
    )

    private data class MamlGuardState(
        var pausedRootByGuard: Boolean = false,
    )

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val listenerRegistered = AtomicBoolean(false)
    private val stateLock = Any()

    private val videoViews = WeakHashMap<View, VideoGuardState>()
    private val mamlViews = WeakHashMap<View, MamlGuardState>()
    private val rearRendererControllers = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())

    private val noArgMethodCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Method>>()
    private val intArgMethodCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Method>>()
    private val fieldCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Field>>()

    @Volatile
    private var displayManager: DisplayManager? = null

    @Volatile
    private var displayListener: DisplayManager.DisplayListener? = null

    @Volatile
    private var rearDisplayId: Int = Display.INVALID_DISPLAY

    @Volatile
    private var rearState: RearScreenState = RearScreenState.ACTIVE

    @Volatile
    private var dozeEnteredAtMs: Long = 0L

    private val inGuardVideoOp = ThreadLocal.withInitial { false }
    private val inGuardMamlOp = ThreadLocal.withInitial { false }

    @Volatile
    private var isMoreDebug: () -> Boolean = { false }

    override fun onHotReloadQuiesce() {
        val dm = displayManager
        val listener = displayListener
        if (dm != null && listener != null) {
            runCatching { dm.unregisterDisplayListener(listener) }
                .onFailure { YLog.warn("$TAG failed to unregister display listener during reload", it) }
        }
        displayListener = null
        displayManager = null
        listenerRegistered.set(false)
        mainHandler.removeCallbacksAndMessages(this)

        // 若热重载时副屏已亮起，先恢复由本模块挂起的 MAML 根，避免画面停滞
        if (rearState == RearScreenState.ACTIVE) {
            resumeGuardedMamlViews()
            resumeGuardedVideos()
        }

        synchronized(stateLock) {
            videoViews.clear()
            mamlViews.clear()
            rearRendererControllers.clear()
        }
        noArgMethodCache.clear()
        intArgMethodCache.clear()
        fieldCache.clear()
    }

    override fun PackageScope.onHook() {
        loadApp("com.xiaomi.subscreencenter") {
            val versionCode = resolveHookPackageVersionCode(
                hookSystemContext,
                hookAppInfo.packageName,
                hookAppInfo.sourceDir,
            )
            val bridge = runtime.manage(
                createDexKitCacheBridge(
                    packageName = hookAppInfo.packageName,
                    packageVersionCode = versionCode,
                    sourceDir = hookAppInfo.sourceDir,
                    dataDir = hookAppInfo.dataDir,
                )
            )

            isMoreDebug = {
                runCatching { hookPrefs.getBoolean(ConfigKeys.MORE_DEBUG, false) }.getOrDefault(false)
            }

            // 尝试立即注册副屏状态监听器
            hookSystemContext?.let { ensureDisplayListener(it) }

            hookSubScreenLauncher()
            hookMamlView()
            hookRendererController()

            resolveTextureVideoViewClassName(bridge)?.let { hookVideoHolderClass(it) }
                ?: hookVideoHolderClass("com.miui.maml.elements.video.TextureVideoView")
            resolveBaseVideoViewClassName(bridge)?.let { hookVideoHolderClass(it) }
                ?: hookVideoHolderClass("com.miui.maml.elements.video.BaseVideoView")

            YLog.info("$TAG initialized, initial rearState=$rearState rearDisplayId=$rearDisplayId")
        }
    }

    private fun PackageScope.hookSubScreenLauncher() {
        runCatching {
            val launcherClass = SUBSCREEN_LAUNCHER_CLASS.toClass().resolve()
            launcherClass.firstMethod {
                name = "onCreate"
                parameterCount = 1
            }.hook {
                after {
                    val context = instance as? Context ?: return@after
                    ensureDisplayListener(context)
                }
            }
        }.onFailure { YLog.warn("$TAG skip SubScreenLauncher hook", it) }
    }

    private fun PackageScope.hookVideoHolderClass(className: String) {
        val classRef = runCatching { className.toClass().resolve() }
            .onFailure { YLog.warn("$TAG class unavailable: $className", it) }
            .getOrNull() ?: return

        runCatching {
            classRef.firstMethod {
                name = "start"
                parameterCount = 0
            }.hook {
                replaceUnit {
                    val view = instance as? View
                    if (view == null) {
                        callOriginal()
                        return@replaceUnit
                    }
                    ensureDisplayListener(view.context)
                    if (!isRearDisplayView(view)) {
                        callOriginal()
                        return@replaceUnit
                    }
                    registerVideoView(view)

                    if (inGuardVideoOp.get() != true && rearState != RearScreenState.ACTIVE) {
                        // 副屏处于熄屏或 AOD 时拦截视频起播，仅对可见附着卡片标记亮屏恢复
                        val shouldResumeLater = view.isAttachedToWindow && view.isShown
                        if (shouldResumeLater) {
                            synchronized(stateLock) {
                                videoViews.getOrPut(view) { VideoGuardState() }.resumeWhenActive = true
                            }
                        }
                        forcePauseVideoViewInternal(view, keepResumeFlag = shouldResumeLater)
                        debugLog("$TAG blocked start() in state=$rearState resumeLater=$shouldResumeLater view=${view.javaClass.simpleName}@${System.identityHashCode(view)}")
                        return@replaceUnit
                    }

                    callOriginal()
                }
            }
        }.onFailure { YLog.warn("$TAG hook start failed on $className", it) }

        listOf("pause", "stopPlayback", "onDetachedFromWindow").forEach { methodName ->
            runCatching {
                classRef.firstMethod {
                    name = methodName
                    parameterCount = 0
                }.hook {
                    before {
                        val view = instance as? View ?: return@before
                        if (inGuardVideoOp.get() == true) return@before
                        if (!isRearDisplayView(view)) return@before
                        synchronized(stateLock) {
                            videoViews[view]?.resumeWhenActive = false
                        }
                    }
                }
            }.onFailure { YLog.warn("$TAG hook $methodName failed on $className", it) }
        }

        runCatching {
            classRef.firstMethod {
                name = "releaseMedia"
                parameterCount = 1
                returnType = Void.TYPE
            }.hook {
                before {
                    val view = instance as? View ?: return@before
                    if (inGuardVideoOp.get() == true) return@before
                    if (!isRearDisplayView(view)) return@before
                    synchronized(stateLock) {
                        videoViews[view]?.resumeWhenActive = false
                    }
                }
            }
        }.onFailure { YLog.warn("$TAG hook releaseMedia failed on $className", it) }

        runCatching {
            classRef.firstMethod {
                name = "onAttachedToWindow"
                parameterCount = 0
            }.hook {
                after {
                    val view = instance as? View ?: return@after
                    ensureDisplayListener(view.context)
                    if (!isRearDisplayView(view)) return@after
                    registerVideoView(view)
                    if (rearState != RearScreenState.ACTIVE) {
                        forcePauseVideoViewInternal(view, keepResumeFlag = false)
                    }
                }
            }
        }.onFailure { YLog.warn("$TAG hook onAttachedToWindow failed on $className", it) }

        runCatching {
            classRef.firstMethod {
                name = "setVideoPath"
                parameterCount = 2
                returnType = Void.TYPE
            }.hook {
                after {
                    val view = instance as? View ?: return@after
                    ensureDisplayListener(view.context)
                    if (isRearDisplayView(view)) {
                        registerVideoView(view)
                    }
                }
            }
        }.onFailure { YLog.warn("$TAG hook setVideoPath failed on $className", it) }

        runCatching {
            classRef.firstMethod {
                name = "setVideoDataSource"
                parameterCount = 1
                returnType = Void.TYPE
                parameters(MediaDataSource::class.java)
            }.hook {
                after {
                    val view = instance as? View ?: return@after
                    ensureDisplayListener(view.context)
                    if (isRearDisplayView(view)) {
                        registerVideoView(view)
                    }
                }
            }
        }.onFailure {
            runCatching {
                classRef.firstMethod {
                    name = "setVideoDataSource"
                    parameterCount = 1
                    returnType = Void.TYPE
                }.hook {
                    after {
                        val view = instance as? View ?: return@after
                        ensureDisplayListener(view.context)
                        if (isRearDisplayView(view)) {
                            registerVideoView(view)
                        }
                    }
                }
            }.onFailure { err -> YLog.warn("$TAG hook setVideoDataSource failed on $className", err) }
        }
    }

    private fun PackageScope.hookMamlView() {
        val classRef = runCatching { MAML_VIEW_CLASS.toClass().resolve() }
            .onFailure { YLog.warn("$TAG MamlView unavailable", it) }
            .getOrNull() ?: return

        runCatching {
            classRef.firstMethod {
                name = "onAttachedToWindow"
                parameterCount = 0
            }.hook {
                after {
                    val view = instance as? View ?: return@after
                    ensureDisplayListener(view.context)
                    if (!isRearDisplayView(view)) return@after
                    registerMamlView(view)
                    // MamlWidget.onAttachedToWindow 会在调用 super 前临时清空 mRoot，
                    // post 一次确保在 mRoot 恢复后也能准确收集其 RendererController。
                    view.post {
                        if (!view.isAttachedToWindow || !isRearDisplayView(view)) return@post
                        registerMamlView(view)
                        if (rearState == RearScreenState.OFF) {
                            pauseSingleMamlViewIfRunning(view)
                        }
                    }
                }
            }
        }.onFailure { YLog.warn("$TAG hook MamlView.onAttachedToWindow failed", it) }

        runCatching {
            classRef.firstMethod {
                name = "onResume"
                parameterCount = 0
            }.hook {
                after {
                    val view = instance as? View ?: return@after
                    if (inGuardMamlOp.get() == true) return@after
                    ensureDisplayListener(view.context)
                    if (!isRearDisplayView(view)) return@after
                    registerMamlView(view)
                    if (rearState == RearScreenState.OFF) {
                        pauseSingleMamlViewIfRunning(view)
                    }
                }
            }
        }.onFailure { YLog.warn("$TAG hook MamlView.onResume failed", it) }

        listOf("onPause", "onDetachedFromWindow").forEach { methodName ->
            runCatching {
                classRef.firstMethod {
                    name = methodName
                    parameterCount = 0
                }.hook {
                    after {
                        val view = instance as? View ?: return@after
                        if (inGuardMamlOp.get() == true) return@after
                        if (!isRearDisplayView(view)) return@after
                        synchronized(stateLock) {
                            mamlViews[view]?.pausedRootByGuard = false
                        }
                    }
                }
            }.onFailure { YLog.warn("$TAG hook MamlView.$methodName failed", it) }
        }
    }

    private fun PackageScope.hookRendererController() {
        val classRef = runCatching { RENDERER_CONTROLLER_CLASS.toClass().resolve() }
            .onFailure { YLog.warn("$TAG RendererController unavailable", it) }
            .getOrNull() ?: return

        runCatching {
            classRef.firstMethod {
                name = "updateIfNeeded"
                parameterCount = 1
                parameters(Long::class.javaPrimitiveType!!)
            }.hook {
                after {
                    // 仅在副屏处于 DOZE 且已过过渡宽限期时介入，亮屏期间零开销直接返回
                    if (rearState != RearScreenState.DOZE) return@after
                    val enteredAt = dozeEnteredAtMs
                    if (enteredAt <= 0L || SystemClock.uptimeMillis() - enteredAt < DOZE_THROTTLE_GRACE_MS) {
                        return@after
                    }
                    val nextDelay = result as? Long ?: return@after
                    // nextDelay == 0L 表示存在即时更新（如时间/通知/触摸），完整放行；
                    // 仅限制常规高频轮询空刷（如 16ms / 33ms）至 >= 1000ms。
                    if (nextDelay <= 0L || nextDelay >= DOZE_MIN_FRAME_INTERVAL_MS) return@after

                    val controller = instance ?: return@after
                    val isRearController = synchronized(stateLock) {
                        rearRendererControllers.contains(controller)
                    }
                    if (!isRearController) return@after
                    result = DOZE_MIN_FRAME_INTERVAL_MS
                }
            }
        }.onFailure { YLog.warn("$TAG hook RendererController.updateIfNeeded failed", it) }
    }

    private fun ensureDisplayListener(context: Context?) {
        val appContext = context?.applicationContext ?: context ?: return
        if (!listenerRegistered.compareAndSet(false, true)) return

        val dm = runCatching {
            appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        }.getOrNull()
        if (dm == null) {
            listenerRegistered.set(false)
            return
        }

        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) {
                    syncRearDisplayState(dm, displayId, "onDisplayAdded")
                }
            }

            override fun onDisplayRemoved(displayId: Int) {
                if (displayId == rearDisplayId) {
                    rearDisplayId = Display.INVALID_DISPLAY
                }
            }

            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) return
                if (rearDisplayId == Display.INVALID_DISPLAY || displayId == rearDisplayId) {
                    syncRearDisplayState(dm, displayId, "onDisplayChanged")
                }
            }
        }

        runCatching {
            dm.registerDisplayListener(listener, mainHandler)
            displayManager = dm
            displayListener = listener
            val rearDisplay = dm.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
            if (rearDisplay != null) {
                rearDisplayId = rearDisplay.displayId
                applyRearDisplayState(rearDisplay.state, "initialSync")
            }
        }.onFailure {
            listenerRegistered.set(false)
            YLog.warn("$TAG failed to register DisplayListener", it)
        }
    }

    private fun syncRearDisplayState(dm: DisplayManager, displayId: Int, reason: String) {
        val display = runCatching { dm.getDisplay(displayId) }.getOrNull() ?: return
        if (rearDisplayId == Display.INVALID_DISPLAY) {
            rearDisplayId = displayId
        }
        if (displayId != rearDisplayId) return
        applyRearDisplayState(display.state, reason)
    }

    private fun applyRearDisplayState(displayState: Int, reason: String) {
        val next = when (displayState) {
            Display.STATE_ON,
            Display.STATE_ON_SUSPEND -> RearScreenState.ACTIVE

            Display.STATE_DOZE,
            Display.STATE_DOZE_SUSPEND -> RearScreenState.DOZE

            else -> RearScreenState.OFF
        }
        val prev = rearState
        if (next == prev && reason != "initialSync") return

        rearState = next
        dozeEnteredAtMs = if (next == RearScreenState.DOZE) SystemClock.uptimeMillis() else 0L

        YLog.info("$TAG rearDisplay state: $prev -> $next (raw=$displayState, reason=$reason)")

        val action = Runnable {
            when (next) {
                RearScreenState.OFF -> {
                    pauseAllRearVideos()
                    pauseAllRearMamlViews()
                }

                RearScreenState.DOZE -> {
                    pauseAllRearVideos()
                    // 从物理黑屏切回 DOZE（如移开遮挡）时，恢复 MAML 以显示 AOD 静态画面
                    resumeGuardedMamlViews()
                }

                RearScreenState.ACTIVE -> {
                    resumeGuardedMamlViews()
                    resumeGuardedVideos()
                }
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run()
        } else {
            mainHandler.post(action)
        }
    }

    private fun registerVideoView(view: View) {
        synchronized(stateLock) {
            videoViews.getOrPut(view) { VideoGuardState() }
        }
    }

    private fun registerMamlView(view: View) {
        synchronized(stateLock) {
            mamlViews.getOrPut(view) { MamlGuardState() }
            collectRendererControllersLocked(view)
        }
    }

    private fun collectRendererControllersLocked(mamlView: View) {
        val root = mamlView.readFieldValue("mRoot") ?: return
        val controllers = root.readFieldValue("mRendererControllers") as? List<*> ?: return
        controllers.forEach { controller ->
            if (controller != null) {
                rearRendererControllers.add(controller)
            }
        }
    }

    private fun pauseAllRearVideos() {
        val snapshot = synchronized(stateLock) { videoViews.keys.toList() }
        var pausedCount = 0
        snapshot.forEach { view ->
            if (!isRearDisplayView(view)) return@forEach
            val activePlayback = isVideoActiveOrTargeted(view)
            val shouldResumeLater = activePlayback && view.isAttachedToWindow && view.isShown
            if (shouldResumeLater) {
                synchronized(stateLock) {
                    videoViews[view]?.resumeWhenActive = true
                }
            }
            if (forcePauseVideoViewInternal(view, keepResumeFlag = shouldResumeLater)) {
                pausedCount++
            }
        }
        if (pausedCount > 0) {
            debugLog("$TAG paused $pausedCount rear video player(s) in state=$rearState")
        }
    }

    private fun resumeGuardedVideos() {
        val toResume = synchronized(stateLock) {
            videoViews.entries.mapNotNull { (view, state) ->
                if (state.resumeWhenActive) {
                    state.resumeWhenActive = false
                    view
                } else {
                    null
                }
            }
        }
        var resumedCount = 0
        toResume.forEach { view ->
            if (rearState != RearScreenState.ACTIVE) return@forEach
            if (!isRearDisplayView(view) || !view.isAttachedToWindow || !view.isShown) return@forEach
            inGuardVideoOp.set(true)
            try {
                runCatching {
                    view.callNoArgMethod("start")
                    resumedCount++
                }.onFailure { YLog.warn("$TAG failed to resume rear video view", it) }
            } finally {
                inGuardVideoOp.set(false)
            }
        }
        if (resumedCount > 0) {
            debugLog("$TAG resumed $resumedCount rear video player(s) on STATE_ON")
        }
    }

    private fun forcePauseVideoViewInternal(view: View, keepResumeFlag: Boolean): Boolean {
        var didPause = false
        inGuardVideoOp.set(true)
        try {
            val wasPlaying = view.callBooleanMethod("isPlaying")
            val targetState = (view.readFieldValue("mTargetState") as? Int) ?: 0
            if (wasPlaying || targetState == STATE_PLAYING) {
                runCatching { view.callNoArgMethod("pause") }
                    .onFailure { YLog.warn("$TAG failed to call pause() on video view", it) }
                didPause = true
            }

            // 兜底：若宿主状态机不同步（如 mCurrentState 未及时切到 PLAYING）导致
            // TextureVideoView.pause() 漏掉，直接暂停底层 MediaPlayer 并同步状态。
            val mp = view.readFieldValue("mMediaPlayer") as? MediaPlayer
            if (mp != null) {
                val mpPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
                if (mpPlaying) {
                    runCatching {
                        mp.pause()
                        view.writeIntFieldValue("mTargetState", STATE_PAUSED)
                        view.callIntArgMethod("updateStateVar", STATE_PAUSED)
                        didPause = true
                    }.onFailure { YLog.warn("$TAG fallback MediaPlayer.pause() failed", it) }
                }
            }

            if (!keepResumeFlag && !wasPlaying && targetState != STATE_PLAYING && !didPause) {
                // 确保非活跃播放器不会在准备完成时偷跑起播
                if (targetState == STATE_PLAYING) {
                    view.writeIntFieldValue("mTargetState", STATE_PAUSED)
                }
            }
        } finally {
            inGuardVideoOp.set(false)
        }
        return didPause
    }

    private fun isVideoActiveOrTargeted(view: View): Boolean {
        if (view.callBooleanMethod("isPlaying")) return true
        val targetState = (view.readFieldValue("mTargetState") as? Int) ?: 0
        if (targetState == STATE_PLAYING) return true
        val mp = view.readFieldValue("mMediaPlayer") as? MediaPlayer
        return mp != null && runCatching { mp.isPlaying }.getOrDefault(false)
    }

    private fun pauseAllRearMamlViews() {
        val snapshot = synchronized(stateLock) { mamlViews.keys.toList() }
        var pausedCount = 0
        snapshot.forEach { view ->
            if (pauseSingleMamlViewIfRunning(view)) {
                pausedCount++
            }
        }
        if (pausedCount > 0) {
            debugLog("$TAG selfPaused $pausedCount rear MamlView root(s) in STATE_OFF")
        }
    }

    private fun pauseSingleMamlViewIfRunning(view: View): Boolean {
        if (!isRearDisplayView(view)) return false
        val root = view.readFieldValue("mRoot") ?: return false
        synchronized(stateLock) {
            collectRendererControllersLocked(view)
        }
        val controllers = root.readFieldValue("mRendererControllers") as? List<*> ?: return false
        val hasRunningController = controllers.any { controller ->
            controller != null && !controller.callBooleanMethod("isSelfPaused")
        }
        if (!hasRunningController) return false

        inGuardMamlOp.set(true)
        try {
            runCatching {
                root.callNoArgMethod("selfPause")
                synchronized(stateLock) {
                    mamlViews.getOrPut(view) { MamlGuardState() }.pausedRootByGuard = true
                }
                return true
            }.onFailure { YLog.warn("$TAG failed to selfPause rear MamlView root", it) }
        } finally {
            inGuardMamlOp.set(false)
        }
        return false
    }

    private fun resumeGuardedMamlViews() {
        val toResume = synchronized(stateLock) {
            mamlViews.entries.mapNotNull { (view, state) ->
                if (state.pausedRootByGuard) {
                    state.pausedRootByGuard = false
                    view
                } else {
                    null
                }
            }
        }
        var resumedCount = 0
        toResume.forEach { view ->
            if (!view.isAttachedToWindow) return@forEach
            val root = view.readFieldValue("mRoot") ?: return@forEach
            inGuardMamlOp.set(true)
            try {
                runCatching {
                    root.callNoArgMethod("selfResume")
                    resumedCount++
                }.onFailure { YLog.warn("$TAG failed to selfResume rear MamlView root", it) }
            } finally {
                inGuardMamlOp.set(false)
            }
        }
        if (resumedCount > 0) {
            debugLog("$TAG selfResumed $resumedCount rear MamlView root(s) on state=$rearState")
        }
    }

    private fun isRearDisplayView(view: View): Boolean {
        val displayId = resolveViewDisplayId(view)
        return displayId != Display.INVALID_DISPLAY && displayId != Display.DEFAULT_DISPLAY
    }

    private fun resolveViewDisplayId(view: View): Int {
        view.display?.let { return it.displayId }
        var ctx: Context? = view.context
        var depth = 0
        while (ctx != null && depth < 8) {
            val d = runCatching { ctx.display }.getOrNull()
            if (d != null) return d.displayId
            ctx = (ctx as? ContextWrapper)?.baseContext
            depth++
        }
        return Display.INVALID_DISPLAY
    }

    private fun debugLog(message: String) {
        if (isMoreDebug()) {
            YLog.debug(message)
        }
    }

    private fun findNoArgMethod(clazz: Class<*>, name: String): Method? {
        return noArgMethodCache.computeIfAbsent(clazz to name) { (cls, methodName) ->
            var cur: Class<*>? = cls
            var found: Method? = null
            while (cur != null && found == null) {
                found = runCatching { cur.getDeclaredMethod(methodName) }.getOrNull()
                cur = cur.superclass
            }
            found?.isAccessible = true
            Optional.ofNullable(found)
        }.orElse(null)
    }

    private fun findIntArgMethod(clazz: Class<*>, name: String): Method? {
        return intArgMethodCache.computeIfAbsent(clazz to name) { (cls, methodName) ->
            var cur: Class<*>? = cls
            var found: Method? = null
            while (cur != null && found == null) {
                found = runCatching {
                    cur.getDeclaredMethod(methodName, Int::class.javaPrimitiveType)
                }.getOrNull()
                cur = cur.superclass
            }
            found?.isAccessible = true
            Optional.ofNullable(found)
        }.orElse(null)
    }

    private fun findField(clazz: Class<*>, name: String): Field? {
        return fieldCache.computeIfAbsent(clazz to name) { (cls, fieldName) ->
            var cur: Class<*>? = cls
            var found: Field? = null
            while (cur != null && found == null) {
                found = runCatching { cur.getDeclaredField(fieldName) }.getOrNull()
                cur = cur.superclass
            }
            found?.isAccessible = true
            Optional.ofNullable(found)
        }.orElse(null)
    }

    private fun Any.callNoArgMethod(name: String): Any? {
        val method = findNoArgMethod(javaClass, name) ?: return null
        return method.invoke(this)
    }

    private fun Any.callIntArgMethod(name: String, arg: Int): Any? {
        val method = findIntArgMethod(javaClass, name) ?: return null
        return method.invoke(this, arg)
    }

    private fun Any.callBooleanMethod(name: String): Boolean {
        return runCatching {
            (callNoArgMethod(name) as? Boolean) ?: false
        }.getOrDefault(false)
    }

    private fun Any.readFieldValue(name: String): Any? {
        return runCatching {
            findField(javaClass, name)?.get(this)
        }.getOrNull()
    }

    private fun Any.writeIntFieldValue(name: String, value: Int) {
        runCatching {
            findField(javaClass, name)?.setInt(this, value)
        }
    }

    private fun PackageScope.resolveTextureVideoViewClassName(
        bridge: DexKitCacheBridge.RecyclableBridge,
    ): String? {
        return resolveDexKitClassValue(
            bridge = bridge,
            cacheKey = TEXTURE_VIDEO_VIEW_CLASS_CACHE_KEY,
        ) {
            findClass {
                searchPackages("com.miui.maml.elements.video")
                matcher {
                    usingStrings(
                        "TextureVideoView",
                        ".position",
                        ".duration",
                        ".playState",
                        "openVideo failed mPath=",
                    )
                }
            }.singleOrNull()
        }
    }

    private fun PackageScope.resolveBaseVideoViewClassName(
        bridge: DexKitCacheBridge.RecyclableBridge,
    ): String? {
        return resolveDexKitClassValue(
            bridge = bridge,
            cacheKey = BASE_VIDEO_VIEW_CLASS_CACHE_KEY,
        ) {
            findClass {
                searchPackages("com.miui.maml.elements.video")
                matcher {
                    usingStrings(
                        "BaseVideoView",
                        ".position",
                        ".duration",
                        ".playState",
                        "openVideo failedmPath=",
                    )
                }
            }.singleOrNull()
        }
    }

    private fun PackageScope.resolveSurfaceVideoViewClassName(
        bridge: DexKitCacheBridge.RecyclableBridge,
    ): String? {
        return resolveDexKitClassValue(
            bridge = bridge,
            cacheKey = SURFACE_VIDEO_VIEW_CLASS_CACHE_KEY,
        ) {
            findClass {
                searchPackages("com.miui.maml.elements.video")
                matcher {
                    usingStrings("SurfaceVideoView", "superwallpaper.SurfaceVideoView")
                }
            }.singleOrNull()
        }
    }
}
