package hk.uwu.reareye.hook.scopes.system.modules

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.SparseBooleanArray
import android.view.KeyEvent
import android.view.MotionEvent
import com.highcapable.kavaref.KavaRef.Companion.asResolver
import com.highcapable.kavaref.KavaRef.Companion.resolve
import hk.uwu.reareye.hook.support.YLog
import hk.uwu.reareye.hook.support.hookPrefs
import hk.uwu.reareye.ui.config.ConfigKeys
import hk.uwu.roxyhook.HotReloadPolicy
import hk.uwu.roxyhook.PackageScope
import hk.uwu.roxyhook.RoxyHooker
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * 背屏唤醒与亮灭控制 Hook（运行于 system 作用域）：
 * 1. 主屏亮屏时保持背屏彻底关闭（跳过 AOD），仅在主屏真从亮变灭时自然唤醒背屏一次；
 * 2. 覆盖背屏平滑彻底关闭（监听硬件大面积覆盖传感器 Touch Sensor Sec, type=33171231）：
 *    - 亮屏时手掌覆盖：先平滑渐暗过渡（约 420ms），再彻底关闭背屏（跳过 AOD 进入纯黑 ASLEEP）；
 *    - 暗屏(AOD)时手掌覆盖：直接彻底关闭背屏；
 *    - 彻底关闭后自动注销传感器监听，零额外待机功耗；
 * 3. 双击背屏三态丝滑切换（完全基于硬件原生双击，零延迟、零误触背部敲击）：
 *    - 亮屏(AWAKE) -> 双击：原版平滑变暗进暗屏 AOD(DOZING)；
 *    - 暗屏(DOZING) -> 双击：原版瞬间亮屏至全亮(AWAKE)；
 *    - 彻底熄屏(ASLEEP) -> 双击：无论主屏亮或灭，瞬间亮屏至全亮(AWAKE)；
 *      主屏亮屏期间双击唤醒后，按可配置超时（默认 10s）无操作自动彻底关闭，触摸背屏重置倒计时，
 *      或覆盖背屏立即关闭。
 * 4. 整合原 DisableSubScreenDoubleTapWakeHook 白名单，彻底消除双 KEEP Hook 冲突。
 */
class SubScreenWakeControlHook : RoxyHooker() {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var scopeRef: PackageScope? = null

    @Volatile
    private var dualScreenCoverManager: Any? = null

    @Volatile
    private var powerManagerServiceImpl: Any? = null

    @Volatile
    private var powerManagerService: Any? = null

    @Volatile
    private var powerManager: PowerManager? = null

    @Volatile
    private var systemContext: Context? = null

    @Volatile
    private var sensorManager: SensorManager? = null

    @Volatile
    private var rearLargeAreaSensor: Sensor? = null

    @Volatile
    private var gravitySensor: Sensor? = null

    @Volatile
    private var isCoverSensorRegistered: Boolean = false

    @Volatile
    private var isFlipSensorRegistered: Boolean = false

    private val sensorLock = Any()

    /** 精确追踪主屏亮灭状态（原子 CAS 防止主屏 Doze 心跳重复触发背屏唤醒）。 */
    @Volatile
    private var mainScreenStateInitialized: Boolean = false

    private val lastMainScreenOn = AtomicBoolean(false)

    /** 主屏熄灭状态下，用户是否通过“覆盖背屏”手动彻底关闭了背屏。 */
    @Volatile
    private var manualCoverOff: Boolean = false

    /** 主屏熄灭后因正面朝上（未翻到背屏）而抑制自动亮背屏的状态标记。 */
    @Volatile
    private var suppressedByFaceUpOnMainSleep: Boolean = false

    /** 主屏亮屏状态下，用户是否通过双击背屏临时手动唤醒了背屏。 */
    @Volatile
    private var manualRearOnWhileMainOn: Boolean = false

    /** 标记当前背屏是否正处于我们主动触发的彻底关闭（ASLEEP）态，避免 handleSleepEvent 时序差把覆盖传感器误注册回去。 */
    @Volatile
    private var rearHardOffActive: Boolean = false

    @Volatile
    private var lastCoverTriggerUptime: Long = 0L

    @Volatile
    private var lastCoverHardOffUptime: Long = 0L

    @Volatile
    private var lastEnforceRearOffUptime: Long = 0L

    private val coverOffToken = AtomicLong(0L)
    private val flipCheckToken = AtomicLong(0L)
    private var pendingCoverHardOffRunnable: Runnable? = null
    private var autoWakeRearRunnable: Runnable? = null
    private var flipCheckTimeoutRunnable: Runnable? = null
    private var manualRearAutoOffRunnable: Runnable? = null
    private var manualRearKeepAliveRunnable: Runnable? = null
    private var manualRearExpireAtUptime: Long = 0L

    /** 主屏息屏后短时重力方向监听器（最多存活 4 秒，命中或超时立刻注销，零待机功耗）。 */
    private val rearFlipSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val values = event?.values ?: return
            if (values.size < 3) return
            val z = values[2]
            if (!z.isFinite()) return

            // Android 标准坐标系：主屏朝上 z ≈ +9.8，背屏朝上 z ≈ -9.8
            if (z <= REAR_FACING_UP_Z_THRESHOLD) {
                val token = flipCheckToken.get()
                mainHandler.post {
                    if (flipCheckToken.get() != token) return@post
                    stopRearFlipCheck()
                    val coverMgr = dualScreenCoverManager
                    if (lastMainScreenOn.get() || (coverMgr != null && isDisplayMarkedOn(coverMgr, MAIN_DISPLAY_GROUP))) {
                        return@post
                    }
                    if (manualCoverOff) return@post
                    suppressedByFaceUpOnMainSleep = false
                    if (getSubScreenWakefulness() == WAKEFULNESS_ASLEEP) {
                        YLog.info("[RearWake] Rear facing up on main sleep (z=${"%.2f".format(z)}) -> waking rear screen")
                        wakeUpSubScreenFullBright(WAKE_REASON_MAIN_OFF_AUTO)
                    }
                }
            } else {
                // 正面朝上（背屏在背面）：若当前背屏未被压黑，立刻压至彻底关闭，并继续等待剩余短窗是否翻面
                if (!rearHardOffActive && getSubScreenWakefulness() != WAKEFULNESS_ASLEEP) {
                    val token = flipCheckToken.get()
                    mainHandler.post {
                        if (flipCheckToken.get() != token) return@post
                        val coverMgr = dualScreenCoverManager
                        if (lastMainScreenOn.get() || (coverMgr != null && isDisplayMarkedOn(coverMgr, MAIN_DISPLAY_GROUP))) {
                            return@post
                        }
                        if (!rearHardOffActive && getSubScreenWakefulness() != WAKEFULNESS_ASLEEP) {
                            YLog.info("[RearWake] Phone stays face-up on main sleep (z=${"%.2f".format(z)}) -> keeping rear OFF")
                            forceSubScreenHardOff("reareye:main_off_face_up_rear_off")
                        }
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    /** 硬件大面积覆盖传感器（Touch Sensor Sec, type=33171231）监听器。 */
    private val coverSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent?) {
            val values = event?.values ?: return
            if (values.isEmpty() || values[0] != 1.0f) return
            if (!isCoverOffAndDoubleTapWakeEnabled()) return

            val now = SystemClock.uptimeMillis()
            if (now - lastCoverTriggerUptime < COVER_DEBOUNCE_MS) return
            lastCoverTriggerUptime = now

            mainHandler.post {
                handlePalmCoverHardOff()
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    override fun PackageScope.onHook() {
        scopeRef = this
        loadSystem {
            scopeRef = this
            hookDualScreenCoverManager()
            hookSubscreenPointerTouchKeepAlive()
            hookOffScreenDoubleTapWakeKey()
        }
    }

    private fun PackageScope.hookDualScreenCoverManager() {
        val coverCls = "com.android.server.power.DualScreenCoverManager".toClass().resolve()

        coverCls.firstConstructor {
            parameterCount = 4
        }.hook {
            hotReloadPolicy = HotReloadPolicy.KEEP
            after {
                instance?.let(::captureCoverManager)
            }
        }

        // 1. 监听亮屏事件
        coverCls.firstMethod {
            name = "handleWakeEvent"
            parameters(Int::class.java, String::class.java, Int::class.java)
            returnType = Void.TYPE
        }.hook {
            hotReloadPolicy = HotReloadPolicy.KEEP
            after {
                val coverMgr = instance ?: return@after
                captureCoverManager(coverMgr)
                val groupId = args(0).int()
                val details = args(1).string()

                if (groupId == MAIN_DISPLAY_GROUP) {
                    lastMainScreenOn.set(true)
                    mainScreenStateInitialized = true
                    cancelPendingAutoWakeRear()
                    stopRearFlipCheck()
                    cancelPendingCoverHardOff()
                    cancelManualRearAutoOff()
                    manualRearOnWhileMainOn = false
                    manualCoverOff = false
                    suppressedByFaceUpOnMainSleep = false

                    if (isKeepRearOffWhenMainOn()) {
                        mainHandler.post {
                            if (
                                isKeepRearOffWhenMainOn() &&
                                !manualRearOnWhileMainOn &&
                                isMainScreenOnNow(coverMgr)
                            ) {
                                forceSubScreenHardOff("reareye:main_on_rear_off")
                            }
                        }
                    }
                } else if (groupId == SUB_DISPLAY_GROUP) {
                    if (isKeepRearOffWhenMainOn() && isMainScreenOnNow(coverMgr)) {
                        if (manualRearOnWhileMainOn || details == WAKE_REASON_MANUAL_DOUBLE_TAP) {
                            rearHardOffActive = false
                            cancelPendingCoverHardOff()
                            manualRearOnWhileMainOn = true
                            scheduleManualRearAutoOff()
                            syncCoverSensorRegistration(active = true)
                        } else {
                            // 主屏亮着期间若被非手动路径拉起背屏，带 500ms 时间戳防抖压回彻底关闭（零轮询开销）
                            val now = SystemClock.uptimeMillis()
                            if (now - lastEnforceRearOffUptime >= ENFORCE_REAR_OFF_DEBOUNCE_MS) {
                                lastEnforceRearOffUptime = now
                                mainHandler.post {
                                    if (
                                        isKeepRearOffWhenMainOn() &&
                                        !manualRearOnWhileMainOn &&
                                        isMainScreenOnNow(coverMgr)
                                    ) {
                                        forceSubScreenHardOff("reareye:enforce_rear_off")
                                    }
                                }
                            }
                        }
                    } else {
                        rearHardOffActive = false
                        cancelPendingCoverHardOff()
                        if (
                            details == WAKE_REASON_MANUAL_DOUBLE_TAP ||
                            details == WAKE_REASON_DOUBLE_TAP ||
                            details == WAKE_REASON_POWER
                        ) {
                            manualCoverOff = false
                            suppressedByFaceUpOnMainSleep = false
                            stopRearFlipCheck()
                        }
                        syncCoverSensorRegistration(active = true)
                    }
                }
            }
        }

        // 2. 监听息屏事件：仅主屏真正 ON->OFF 跳变时自然唤醒一次背屏
        coverCls.firstMethod {
            name = "handleSleepEvent"
            parameters(Int::class.java, String::class.java, Int::class.java)
            returnType = Void.TYPE
        }.hook {
            hotReloadPolicy = HotReloadPolicy.KEEP
            after {
                val coverMgr = instance ?: return@after
                captureCoverManager(coverMgr)
                val groupId = args(0).int()
                val details = args(1).string()

                if (groupId == MAIN_DISPLAY_GROUP) {
                    // 使用原子 CAS 检测真正的 ON -> OFF（含进入息屏显示 dozeSource）跳变：
                    // 第 1 次跳变唤醒背屏一次，之后息屏显示期间所有高频 dozeSource 心跳全部直接忽略！
                    val transitionedFromOn = lastMainScreenOn.compareAndSet(true, false)
                    mainScreenStateInitialized = true
                    if (!transitionedFromOn) return@after

                    cancelManualRearAutoOff()
                    manualRearOnWhileMainOn = false

                    if (!manualCoverOff) {
                        if (isWakeOnlyWhenRearFacingUp()) {
                            startRearFlipCheckOnMainSleep(coverMgr)
                        } else if (isKeepRearOffWhenMainOn()) {
                            scheduleAutoWakeRearOnMainSleep(coverMgr)
                        }
                    }
                } else if (groupId == SUB_DISPLAY_GROUP) {
                    val rearState = getSubScreenWakefulness()
                    if (rearHardOffActive || rearState == WAKEFULNESS_ASLEEP) {
                        syncCoverSensorRegistration(active = false)
                        if (manualRearOnWhileMainOn) {
                            manualRearOnWhileMainOn = false
                            cancelManualRearAutoOff()
                        }
                    } else {
                        // 背屏仅进入暗屏(DOZING)时保持覆盖传感器注册，以便暗屏也能一盖彻底关屏
                        syncCoverSensorRegistration(active = true)
                    }
                }
            }
        }

        // 3. 统一接管 isScreenSkippedWakeup（同时完整兼容原版 DisableSubScreenDoubleTapWakeHook 白名单）
        coverCls.firstMethod {
            name = "isScreenSkippedWakeup"
            parameters(Int::class.java, String::class.java, Int::class.java)
            returnType = Boolean::class.java
        }.hook {
            hotReloadPolicy = HotReloadPolicy.KEEP
            before {
                val coverMgr = instance ?: return@before
                captureCoverManager(coverMgr)
                val groupId = args(0).int()
                val details = args(1).string()
                if (groupId != SUB_DISPLAY_GROUP) return@before

                // 兼容原版：主屏前台在“禁用背屏双击唤醒”应用白名单内时拦截双击唤醒
                if (details == WAKE_REASON_DOUBLE_TAP && isMainForegroundInDoubleTapWakeBlacklist(coverMgr)) {
                    result = true
                    debugLog("Skipped subscreen double-tap wake for blacklisted foreground app")
                    return@before
                }

                val now = SystemClock.uptimeMillis()

                // 规则 A：主屏亮屏时保持背屏关闭，仅放行用户双击背屏触发的手动唤醒
                if (isKeepRearOffWhenMainOn() && isMainScreenOnNow(coverMgr)) {
                    if (manualRearOnWhileMainOn || details == WAKE_REASON_MANUAL_DOUBLE_TAP) {
                        return@before
                    }
                    result = true
                    debugLog("Blocked rear wakeup while main screen is ON: details=$details")
                    return@before
                }

                // 规则 B：主屏熄灭状态下，用户通过覆盖彻底关闭背屏后的冷却与被动唤醒过滤
                if (manualCoverOff && isCoverOffAndDoubleTapWakeEnabled()) {
                    if (now - lastCoverHardOffUptime < COVER_OFF_WAKE_COOLDOWN_MS) {
                        result = true
                        debugLog("Blocked rear bounce wakeup during cover-off cooldown: details=$details")
                        return@before
                    }
                    if (details == WAKE_REASON_MANUAL_DOUBLE_TAP || details == WAKE_REASON_DOUBLE_TAP) {
                        manualCoverOff = false
                        return@before
                    }
                    if (details != WAKE_REASON_POWER) {
                        // 通知/抬手等非主动操作保持背屏彻底关闭
                        result = true
                        debugLog("Kept rear OFF after palm-cover hard off for passive wakeup: details=$details")
                        return@before
                    }
                }

                // 规则 C：主屏熄灭且手机正面朝上（未翻面）时，仅放行主动操作与翻面检测唤醒
                if ((suppressedByFaceUpOnMainSleep || isFlipSensorRegistered) && isWakeOnlyWhenRearFacingUp()) {
                    if (
                        details == WAKE_REASON_MANUAL_DOUBLE_TAP ||
                        details == WAKE_REASON_DOUBLE_TAP ||
                        details == WAKE_REASON_POWER ||
                        details == WAKE_REASON_MAIN_OFF_AUTO
                    ) {
                        suppressedByFaceUpOnMainSleep = false
                        stopRearFlipCheck()
                        return@before
                    }
                    result = true
                    debugLog("Kept rear OFF while phone is face-up after main sleep: details=$details")
                    return@before
                }
            }
        }
    }

    /**
     * 监听背屏触摸事件，仅用于：
     * 1. 主屏亮屏期间手动唤醒背屏后，用户操作背屏时自动重置自动熄屏倒计时；
     * 2. 确保背屏亮起时覆盖传感器已注册（应对热重载后首次触摸）。
     * 完全不拦截任何点击事件，保证原版双击变暗 0ms 延迟、100% 跟手！
     */
    private fun PackageScope.hookSubscreenPointerTouchKeepAlive() {
        val managerCls =
            "com.miui.server.input.gesture.multifingergesture.MiuiSubScreenMultiFingerGestureManager"
                .toClass()
                .resolve()

        managerCls.firstMethod {
            name = "onPointerEvent"
            parameters(MotionEvent::class.java)
            returnType = Void.TYPE
        }.hook {
            hotReloadPolicy = HotReloadPolicy.KEEP
            before {
                val event = args(0).value as? MotionEvent ?: return@before
                val action = event.actionMasked
                if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                    if (manualRearOnWhileMainOn) {
                        scheduleManualRearAutoOff()
                    }
                    if (!isCoverSensorRegistered && isCoverOffAndDoubleTapWakeEnabled()) {
                        syncCoverSensorRegistration(active = true)
                    }
                }
            }
        }
    }

    /**
     * 监听背屏彻底黑屏（ASLEEP）下触摸芯片原生上报的硬件双击键 KEYCODE_WAKEUP (224)：
     * - 熄屏状态下轻轻双击背屏 -> 100% 瞬间亮屏至全亮(AWAKE)，无论主屏亮屏还是灭屏！
     * - 主屏亮屏时唤醒 -> 启动可调自动熄屏倒计时（触摸重置、覆盖立刻关闭）。
     * - 覆盖刚关屏 650ms 冷却期内吞掉抖动，避免抬手误亮。
     */
    private fun PackageScope.hookOffScreenDoubleTapWakeKey() {
        val pwmCls = "com.android.server.policy.BaseMiuiPhoneWindowManager".toClass().resolve()

        pwmCls.firstMethod {
            name = "interceptKeyBeforeQueueingInternal"
            parameters(KeyEvent::class.java, Int::class.java, Boolean::class.java)
            returnType = Int::class.java
        }.hook {
            hotReloadPolicy = HotReloadPolicy.KEEP
            before {
                if (!isCoverOffAndDoubleTapWakeEnabled() && !isKeepRearOffWhenMainOn()) return@before
                val event = args(0).value as? KeyEvent ?: return@before
                if (event.keyCode != KEYCODE_WAKEUP) return@before

                val displayId = getKeyEventDisplayId(event)
                if (displayId != SUB_DISPLAY_GROUP) return@before

                val now = SystemClock.uptimeMillis()
                // 覆盖刚关屏后的短暂冷却期，防止手掌离开产生抖动误亮
                if (now - lastCoverHardOffUptime < COVER_OFF_WAKE_COOLDOWN_MS) {
                    result = 0
                    return@before
                }

                val coverMgr = dualScreenCoverManager
                val mainOn = isMainScreenOnNow(coverMgr)
                val rearState = getSubScreenWakefulness()

                // 仅在按下瞬间处理唤醒逻辑
                if (event.action != KeyEvent.ACTION_DOWN) {
                    if (mainOn && isKeepRearOffWhenMainOn() && !manualRearOnWhileMainOn) {
                        result = 0
                    }
                    return@before
                }

                // 遵守原版主屏前台白名单（比如横屏游戏禁用背屏双击唤醒）
                if (coverMgr != null && isMainForegroundInDoubleTapWakeBlacklist(coverMgr)) {
                    result = 0
                    return@before
                }

                if (mainOn && isKeepRearOffWhenMainOn()) {
                    // 主屏亮屏且背屏强制关闭时：
                    if (!isCoverOffAndDoubleTapWakeEnabled()) {
                        // 如果只开了“主屏亮关背屏”且没开“双击唤醒/覆盖关屏”，保持纯强制关闭
                        result = 0
                        return@before
                    }
                    // 开启了双击三态唤醒：主屏亮着时双击黑屏/暗屏背屏 -> 立刻临时亮屏 + 启动自动熄屏倒计时
                    result = 0
                    mainHandler.post {
                        handleDoubleTapManualWake("double_tap_while_main_on")
                    }
                } else if (rearState == WAKEFULNESS_ASLEEP || manualCoverOff) {
                    // 主屏灭屏且背屏处于彻底熄屏（ASLEEP）：双击直接亮起至全亮(AWAKE)
                    result = 0
                    mainHandler.post {
                        handleDoubleTapManualWake("double_tap_from_asleep")
                    }
                }
                // 其余情况（例如主屏灭屏 + 背屏处于暗屏 DOZING）：直接交给系统原生双击亮屏，零干预！
            }
        }
    }

    /**
     * 覆盖背屏传感器（Touch Sensor Sec, type=33171231）触发：
     * - 若当前背屏为亮屏(AWAKE)：先走原生平滑渐暗（进 AOD 暗屏动画约 420ms），随后彻底关闭至纯黑(ASLEEP)；
     * - 若当前背屏为暗屏(DOZING)：立刻彻底关闭至纯黑(ASLEEP)。
     */
    private fun handlePalmCoverHardOff() {
        val rearState = getSubScreenWakefulness()
        if (rearState == WAKEFULNESS_ASLEEP) {
            syncCoverSensorRegistration(active = false)
            return
        }

        val mainOn = isMainScreenOnNow(dualScreenCoverManager)
        cancelPendingAutoWakeRear()
        stopRearFlipCheck()
        cancelManualRearAutoOff()
        cancelPendingCoverHardOff()
        suppressedByFaceUpOnMainSleep = false

        if (mainOn) {
            manualRearOnWhileMainOn = false
        } else {
            manualCoverOff = true
        }

        val token = coverOffToken.incrementAndGet()
        if (rearState == WAKEFULNESS_AWAKE) {
            YLog.info("[RearWake] Palm cover detected (AWAKE, mainOn=$mainOn) -> fade dim then hard OFF")
            // 第一步：触发系统原生平滑渐暗过渡（无论在主页还是第三方背屏 App 都能优雅渐暗）
            triggerNativeSoftDim()
            // 第二步：约 420ms 渐暗收尾后彻底关闭背屏（跳过 AOD 进入纯黑 ASLEEP）
            val hardOffTask = Runnable {
                pendingCoverHardOffRunnable = null
                if (coverOffToken.get() != token) return@Runnable
                lastCoverHardOffUptime = SystemClock.uptimeMillis()
                forceSubScreenHardOff("reareye:palm_cover_hard_off")
            }
            pendingCoverHardOffRunnable = hardOffTask
            mainHandler.postDelayed(hardOffTask, COVER_FADE_TO_OFF_DELAY_MS)
        } else {
            YLog.info("[RearWake] Palm cover detected (DOZING, mainOn=$mainOn) -> immediate hard OFF")
            lastCoverHardOffUptime = SystemClock.uptimeMillis()
            forceSubScreenHardOff("reareye:palm_cover_hard_off_from_doze")
        }
    }

    /** 双击熄屏背屏 -> 瞬间唤醒至全亮(AWAKE)；主屏亮着时同时开启可调自动熄屏倒计时。 */
    private fun handleDoubleTapManualWake(source: String) {
        val mainOn = isMainScreenOnNow(dualScreenCoverManager)
        cancelPendingAutoWakeRear()
        stopRearFlipCheck()
        cancelPendingCoverHardOff()
        manualCoverOff = false
        suppressedByFaceUpOnMainSleep = false

        if (mainOn && isKeepRearOffWhenMainOn()) {
            manualRearOnWhileMainOn = true
            val timeoutSec = getManualWakeTimeoutSec()
            YLog.info("[RearWake] Double-tap wake rear while main ON (source=$source, timeoutSec=$timeoutSec)")
            wakeUpSubScreenFullBright(WAKE_REASON_MANUAL_DOUBLE_TAP)
            scheduleManualRearAutoOff()
            syncCoverSensorRegistration(active = true)
        } else {
            manualRearOnWhileMainOn = false
            YLog.info("[RearWake] Double-tap wake rear to bright (source=$source, mainOn=$mainOn)")
            wakeUpSubScreenFullBright(WAKE_REASON_MANUAL_DOUBLE_TAP)
            syncCoverSensorRegistration(active = true)
        }
    }

    private fun scheduleManualRearAutoOff() {
        cancelManualRearAutoOff()
        if (!manualRearOnWhileMainOn) return
        if (!isKeepRearOffWhenMainOn()) return

        val timeoutSec = getManualWakeTimeoutSec()
        if (timeoutSec <= 0) {
            debugLog("Manual rear wake auto-off disabled (∞)")
            return
        }

        val timeoutMs = timeoutSec * 1000L
        manualRearExpireAtUptime = SystemClock.uptimeMillis() + timeoutMs

        val autoOffTask = Runnable {
            manualRearAutoOffRunnable = null
            cancelManualRearKeepAlive()
            if (!manualRearOnWhileMainOn) return@Runnable
            if (!isKeepRearOffWhenMainOn()) return@Runnable
            if (!isMainScreenOnNow(dualScreenCoverManager)) {
                manualRearOnWhileMainOn = false
                return@Runnable
            }
            manualRearOnWhileMainOn = false
            YLog.info("[RearWake] Manual rear wake timeout (${timeoutSec}s) -> fade/hard OFF")
            // 同样先柔和渐暗再彻底黑屏，视觉观感更舒适
            val token = coverOffToken.incrementAndGet()
            triggerNativeSoftDim()
            val task = Runnable {
                pendingCoverHardOffRunnable = null
                if (coverOffToken.get() != token) return@Runnable
                if (manualRearOnWhileMainOn) return@Runnable
                forceSubScreenHardOff("reareye:manual_wake_timeout")
            }
            pendingCoverHardOffRunnable = task
            mainHandler.postDelayed(task, COVER_FADE_TO_OFF_DELAY_MS)
        }
        manualRearAutoOffRunnable = autoOffTask
        mainHandler.postDelayed(autoOffTask, timeoutMs)

        // 若自定义秒数大于系统原生 10s 超时，倒计时结束前定期续亮避免中途提前变暗
        if (timeoutMs > NATIVE_SUBSCREEN_TIMEOUT_GUARD_MS) {
            scheduleManualRearKeepAlive()
        }
    }

    private fun scheduleManualRearKeepAlive() {
        cancelManualRearKeepAlive()
        val task = object : Runnable {
            override fun run() {
                if (!manualRearOnWhileMainOn) return
                val remaining = manualRearExpireAtUptime - SystemClock.uptimeMillis()
                if (remaining <= KEEP_ALIVE_STOP_MARGIN_MS) return
                if (!isMainScreenOnNow(dualScreenCoverManager)) return
                pokeSubScreenUserActivity()
                val nextDelay = KEEP_ALIVE_INTERVAL_MS.coerceAtMost(remaining - KEEP_ALIVE_STOP_MARGIN_MS)
                if (nextDelay >= 500L) {
                    mainHandler.postDelayed(this, nextDelay)
                }
            }
        }
        manualRearKeepAliveRunnable = task
        mainHandler.postDelayed(task, KEEP_ALIVE_INTERVAL_MS)
    }

    private fun cancelManualRearAutoOff() {
        manualRearAutoOffRunnable?.let { mainHandler.removeCallbacks(it) }
        manualRearAutoOffRunnable = null
        manualRearExpireAtUptime = 0L
        cancelManualRearKeepAlive()
    }

    private fun cancelManualRearKeepAlive() {
        manualRearKeepAliveRunnable?.let { mainHandler.removeCallbacks(it) }
        manualRearKeepAliveRunnable = null
    }

    private fun cancelPendingCoverHardOff() {
        coverOffToken.incrementAndGet()
        pendingCoverHardOffRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCoverHardOffRunnable = null
    }

    private fun scheduleAutoWakeRearOnMainSleep(coverMgr: Any) {
        cancelPendingAutoWakeRear()
        val task = Runnable {
            autoWakeRearRunnable = null
            if (!isKeepRearOffWhenMainOn()) return@Runnable
            if (manualCoverOff) return@Runnable
            if (lastMainScreenOn.get() || isDisplayMarkedOn(coverMgr, MAIN_DISPLAY_GROUP)) return@Runnable
            if (getSubScreenWakefulness() != WAKEFULNESS_ASLEEP) return@Runnable
            YLog.info("[RearWake] Main screen ON->OFF transition -> waking rear screen once")
            wakeUpSubScreenFullBright(WAKE_REASON_MAIN_OFF_AUTO)
        }
        autoWakeRearRunnable = task
        mainHandler.postDelayed(task, AUTO_WAKE_REAR_DELAY_MS)
    }

    private fun cancelPendingAutoWakeRear() {
        autoWakeRearRunnable?.let { mainHandler.removeCallbacks(it) }
        autoWakeRearRunnable = null
    }

    /**
     * 主屏息屏后开启最长 4 秒的短时重力方向检测：
     * - 手机已翻面或 4 秒内翻至背屏朝上（z <= -2.5）-> 立刻注销传感器并自然唤醒背屏；
     * - 4 秒内一直保持正面朝上 -> 自动注销传感器（零待机功耗），保持背屏彻底关闭。
     */
    private fun startRearFlipCheckOnMainSleep(coverMgr: Any) {
        cancelPendingAutoWakeRear()
        stopRearFlipCheck()
        val mgr = resolveSensorManager()
        val sensor = gravitySensor ?: mgr?.let {
            it.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: it.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }?.also { gravitySensor = it }

        if (mgr == null || sensor == null) {
            YLog.warn("[RearWake] Gravity/Accelerometer sensor unavailable, fallback to auto wake")
            if (isKeepRearOffWhenMainOn()) {
                scheduleAutoWakeRearOnMainSleep(coverMgr)
            }
            return
        }

        val token = flipCheckToken.incrementAndGet()
        synchronized(sensorLock) {
            val ok = runCatching {
                mgr.registerListener(
                    rearFlipSensorListener,
                    sensor,
                    SensorManager.SENSOR_DELAY_UI,
                    mainHandler,
                )
            }.getOrDefault(false)
            isFlipSensorRegistered = ok
            debugLog("Started main-sleep rear-facing gravity check (${sensor.name}): ok=$ok")
            if (!ok) {
                if (isKeepRearOffWhenMainOn()) {
                    scheduleAutoWakeRearOnMainSleep(coverMgr)
                }
                return
            }
        }

        val timeoutTask = Runnable {
            flipCheckTimeoutRunnable = null
            if (flipCheckToken.get() != token) return@Runnable
            stopRearFlipCheck()
            if (lastMainScreenOn.get() || isDisplayMarkedOn(coverMgr, MAIN_DISPLAY_GROUP)) return@Runnable
            suppressedByFaceUpOnMainSleep = true
            if (getSubScreenWakefulness() != WAKEFULNESS_ASLEEP) {
                forceSubScreenHardOff("reareye:main_off_face_up_timeout")
            }
            YLog.info("[RearWake] Main sleep face-up window (${REAR_FLIP_CHECK_WINDOW_MS}ms) ended -> rear stays OFF (0 sensor drain)")
        }
        flipCheckTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, REAR_FLIP_CHECK_WINDOW_MS)
    }

    private fun stopRearFlipCheck() {
        flipCheckToken.incrementAndGet()
        flipCheckTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        flipCheckTimeoutRunnable = null
        synchronized(sensorLock) {
            if (!isFlipSensorRegistered) return
            runCatching {
                resolveSensorManager()?.unregisterListener(rearFlipSensorListener)
            }
            isFlipSensorRegistered = false
            debugLog("Stopped main-sleep rear-facing gravity check")
        }
    }

    /** 触发背屏系统原生平滑渐暗（flags=0 -> 柔和淡出进入暗屏）。 */
    private fun triggerNativeSoftDim() {
        val pm = powerManager ?: return
        runCatching {
            pm.asResolver().firstMethod {
                name = "goToSleep"
                parameters(Int::class.java, Long::class.java, Int::class.java, Int::class.java)
            }.invoke(
                SUB_DISPLAY_GROUP,
                SystemClock.uptimeMillis(),
                SLEEP_REASON_APPLICATION,
                0,
            )
        }.onFailure {
            debugLog("triggerNativeSoftDim failed: ${it.message}")
        }
    }

    /** 跳过背屏 AOD，安全彻底关闭背屏至纯黑 ASLEEP / STATE_OFF，并严格注销覆盖传感器以零待机耗电。 */
    private fun forceSubScreenHardOff(details: String) {
        rearHardOffActive = true
        syncCoverSensorRegistration(active = false)
        val pm = powerManager
        if (pm == null) {
            YLog.warn("[RearWake] Cannot hard OFF rear screen: powerManager is null (details=$details)")
            return
        }

        val ok = runCatching {
            pm.asResolver().firstMethod {
                name = "goToSleep"
                parameters(Int::class.java, Long::class.java, Int::class.java, Int::class.java)
            }.invoke(
                SUB_DISPLAY_GROUP,
                SystemClock.uptimeMillis(),
                SLEEP_REASON_USER,
                GO_TO_SLEEP_FLAG_NO_DOZE,
            )
            true
        }.onFailure {
            YLog.error("[RearWake] PowerManager.goToSleep(NO_DOZE) failed for details=$details", it)
        }.getOrDefault(false)

        if (ok) {
            debugLog("Forced rear screen hard OFF (NO_DOZE): details=$details")
        }
    }

    /** 将背屏唤醒至全亮状态（AWAKE），并主动刷新用户活动以确保亮到正常亮度。 */
    private fun wakeUpSubScreenFullBright(details: String) {
        rearHardOffActive = false
        val targetPm = powerManager ?: return
        runCatching {
            val now = SystemClock.uptimeMillis()
            targetPm.asResolver().firstMethod {
                name = "wakeUp"
                parameters(Long::class.java, Int::class.java, String::class.java, Int::class.java)
            }.invoke(now, WAKE_REASON_GESTURE, details, SUB_DISPLAY_GROUP)
            pokeSubScreenUserActivity()
        }.onFailure {
            YLog.error("[RearWake] PowerManager.wakeUp(subscreen) failed", it)
        }
    }

    private fun pokeSubScreenUserActivity() {
        val pms = powerManagerService ?: runCatching {
            powerManagerServiceImpl?.asResolver()?.firstField { name = "mPowerManagerService" }?.get()
        }.getOrNull()?.also { powerManagerService = it } ?: return

        runCatching {
            pms.asResolver().firstMethod {
                name = "userActivitySecondaryDisplay"
                parameters(
                    Int::class.java,
                    Long::class.java,
                    Int::class.java,
                    Int::class.java,
                    Int::class.java,
                )
            }.invoke(
                SUB_DISPLAY_GROUP,
                SystemClock.uptimeMillis(),
                USER_ACTIVITY_EVENT_TOUCH,
                0,
                SYSTEM_UID,
            )
        }.onFailure {
            debugLog("userActivitySecondaryDisplay failed: ${it.message}")
        }
    }

    /** 按需动态注册/注销背屏硬件覆盖传感器（type=33171231），背屏彻底关闭时自动注销 0 功耗。 */
    private fun syncCoverSensorRegistration(active: Boolean) {
        val shouldRegister = active && isCoverOffAndDoubleTapWakeEnabled()
        synchronized(sensorLock) {
            if (shouldRegister == isCoverSensorRegistered) return
            val mgr = resolveSensorManager() ?: return
            val sensor = rearLargeAreaSensor ?: mgr.getDefaultSensor(SENSOR_TYPE_LARGE_AREA_DETECT_SEC)
                ?.also { rearLargeAreaSensor = it }
            if (sensor == null) {
                debugLog("Rear large area sensor ($SENSOR_TYPE_LARGE_AREA_DETECT_SEC) not found")
                return
            }

            if (shouldRegister) {
                val ok = runCatching {
                    mgr.registerListener(
                        coverSensorListener,
                        sensor,
                        SensorManager.SENSOR_DELAY_NORMAL,
                        mainHandler,
                    )
                }.getOrDefault(false)
                isCoverSensorRegistered = ok
                debugLog("Registered rear palm-cover sensor ($SENSOR_TYPE_LARGE_AREA_DETECT_SEC): ok=$ok")
            } else {
                runCatching {
                    mgr.unregisterListener(coverSensorListener)
                }
                isCoverSensorRegistered = false
                debugLog("Unregistered rear palm-cover sensor")
            }
        }
    }

    private fun resolveSensorManager(): SensorManager? {
        sensorManager?.let { return it }
        val ctx = systemContext ?: return null
        return runCatching {
            ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        }.getOrNull()?.also { sensorManager = it }
    }

    private fun getSubScreenWakefulness(): Int {
        val impl = powerManagerServiceImpl
        if (impl != null) {
            runCatching {
                val value = impl.asResolver().firstMethod {
                    name = "getSecondaryDisplayWakefulnessLocked"
                    parameterCount = 0
                }.invoke() as? Int
                if (value != null) return value
            }
        }
        val coverMgr = dualScreenCoverManager
        return if (coverMgr != null && isDisplayMarkedOn(coverMgr, SUB_DISPLAY_GROUP)) {
            WAKEFULNESS_AWAKE
        } else {
            WAKEFULNESS_DOZING
        }
    }

    private fun captureCoverManager(instance: Any) {
        dualScreenCoverManager = instance
        runCatching {
            val resolver = instance.asResolver()
            if (systemContext == null) {
                systemContext = resolver.firstField { name = "mContext" }.get<Context>()
            }
            if (powerManager == null) {
                powerManager = resolver.firstField { name = "mPowerManager" }.get<PowerManager>()
            }
            if (powerManagerServiceImpl == null) {
                powerManagerServiceImpl = resolver.firstField { name = "mPowerManagerServiceImpl" }.get()
            }
            if (!mainScreenStateInitialized) {
                lastMainScreenOn.set(isDisplayMarkedOn(instance, MAIN_DISPLAY_GROUP))
                mainScreenStateInitialized = true
                // 启动初始化时如果背屏是亮着或 AOD，则同步注册覆盖传感器
                if (getSubScreenWakefulness() != WAKEFULNESS_ASLEEP) {
                    syncCoverSensorRegistration(active = true)
                }
            }
        }
    }

    private fun isMainForegroundInDoubleTapWakeBlacklist(coverMgr: Any): Boolean {
        val disabledApps = currentHookPrefs()?.getStringSet(ConfigKeys.SUBSCREEN_DOUBLE_TAP_WAKE_DISABLED_APPS)
            ?: emptySet()
        if (disabledApps.isEmpty()) return false
        val pkg = runCatching { coverMgr.mainDisplayForegroundPackageName() }.getOrNull()
        return pkg != null && pkg in disabledApps
    }

    private fun isMainScreenOnNow(coverMgr: Any?): Boolean {
        if (coverMgr != null) {
            return isDisplayMarkedOn(coverMgr, MAIN_DISPLAY_GROUP)
        }
        return lastMainScreenOn.get()
    }

    private fun isDisplayMarkedOn(coverMgr: Any, displayId: Int): Boolean {
        return runCatching {
            val states = coverMgr.asResolver()
                .firstField { name = "mScreenStates" }
                .get<SparseBooleanArray>()
            states?.get(displayId, false) ?: false
        }.getOrDefault(false)
    }

    private fun getKeyEventDisplayId(event: KeyEvent): Int {
        return runCatching {
            event.asResolver().firstMethod {
                name = "getDisplayId"
                parameterCount = 0
            }.invoke() as? Int ?: -1
        }.getOrDefault(-1)
    }

    private fun currentHookPrefs() = scopeRef?.hookPrefs

    private fun isKeepRearOffWhenMainOn(): Boolean =
        currentHookPrefs()?.getBoolean(ConfigKeys.HOOK_SUBSCREEN_OFF_WHEN_MAIN_ON, false) ?: false

    private fun isWakeOnlyWhenRearFacingUp(): Boolean =
        currentHookPrefs()?.getBoolean(ConfigKeys.HOOK_SUBSCREEN_WAKE_ONLY_WHEN_REAR_FACING_UP, true) ?: true

    private fun isCoverOffAndDoubleTapWakeEnabled(): Boolean =
        currentHookPrefs()?.getBoolean(ConfigKeys.HOOK_SUBSCREEN_TRIPLE_TAP_TOGGLE, false) ?: false

    private fun getManualWakeTimeoutSec(): Int =
        currentHookPrefs()
            ?.getFloat(
                ConfigKeys.SUBSCREEN_MANUAL_WAKE_TIMEOUT_SEC,
                ConfigKeys.SUBSCREEN_MANUAL_WAKE_TIMEOUT_SEC_DEFAULT,
            )
            ?.roundToInt()
            ?.coerceIn(0, 60)
            ?: ConfigKeys.SUBSCREEN_MANUAL_WAKE_TIMEOUT_SEC_DEFAULT.roundToInt()

    private fun debugLog(msg: String) {
        if (currentHookPrefs()?.getBoolean(ConfigKeys.MORE_DEBUG, false) == true) {
            YLog.debug("[RearWake] $msg")
        }
    }

    companion object {
        private const val MAIN_DISPLAY_GROUP = 0
        private const val SUB_DISPLAY_GROUP = 1
        private const val SYSTEM_UID = 1000

        /** 小米背屏大面积掌压覆盖传感器：xiaomi.sensor.large_area_detect_sec */
        private const val SENSOR_TYPE_LARGE_AREA_DETECT_SEC = 33171231

        private const val WAKEFULNESS_ASLEEP = 0
        private const val WAKEFULNESS_AWAKE = 1
        private const val WAKEFULNESS_DOZING = 3

        private const val SLEEP_REASON_APPLICATION = 0
        private const val SLEEP_REASON_USER = 6
        private const val GO_TO_SLEEP_FLAG_NO_DOZE = 1

        private const val WAKE_REASON_GESTURE = 4
        private const val USER_ACTIVITY_EVENT_TOUCH = 2
        private const val KEYCODE_WAKEUP = 224

        private const val WAKE_REASON_DOUBLE_TAP = "android.policy:KEY"
        private const val WAKE_REASON_POWER = "android.policy:POWER"
        private const val WAKE_REASON_MANUAL_DOUBLE_TAP = "reareye:double_tap_wake"
        private const val WAKE_REASON_MAIN_OFF_AUTO = "reareye:main_off_rear_on"

        private const val AUTO_WAKE_REAR_DELAY_MS = 180L
        private const val REAR_FLIP_CHECK_WINDOW_MS = 4000L
        /** Android 坐标系：主屏朝上 z ≈ +9.8，背屏朝上 z ≈ -9.8；小于 -2.5 表示背屏已明显朝上。 */
        private const val REAR_FACING_UP_Z_THRESHOLD = -2.5f
        private const val COVER_DEBOUNCE_MS = 900L
        private const val COVER_FADE_TO_OFF_DELAY_MS = 420L
        private const val COVER_OFF_WAKE_COOLDOWN_MS = 650L
        private const val ENFORCE_REAR_OFF_DEBOUNCE_MS = 500L

        private const val NATIVE_SUBSCREEN_TIMEOUT_GUARD_MS = 9000L
        private const val KEEP_ALIVE_INTERVAL_MS = 6000L
        private const val KEEP_ALIVE_STOP_MARGIN_MS = 1500L
    }
}
