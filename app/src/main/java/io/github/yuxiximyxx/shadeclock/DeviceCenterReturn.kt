package io.github.yuxiximyxx.shadeclock

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 设备中心退出返回控制中心（v2.0.39，小乐点名；新功能第 1 次
 * 迭代，先在独立版做、验通后再合进魔方）。
 *
 * 现象（小乐录屏）：控制中心里点「设备中心」展开后，按返回
 * 退出直接落到桌面，而不是像 WLAN 等磁贴那样回到控制中心。
 *
 * 机制（SystemUI 反编译逐环核实，本机 dex）：
 * - 控制中心的设备中心卡片内容由外部插件提供
 *   （SuperDevicePlugin，action
 *   com.hihonor.controlcenter.action.CONTROL_CENTER，提供方
 *   是 com.hihonor.controlcenter 一系的应用）；点卡片展开时
 *   插件回调 SystemUI 的
 *   SuperDevicePanelController$3$1.startSuperDevice(
 *   FrameLayout, Intent)，该方法转手
 *   ActivityStarter.postStartActivityDismissingKeyguard(
 *   intent, 0, 动画控制器）——即拉起设备中心应用的全屏
 *   Activity 并顺势收起面板。Activity 结束（返回）后焦点
 *   自然回到桌面，所以「退出落桌面」。
 * - WLAN 的半屏浮窗是另一套架构：磁贴详情 View 由
 *   SystemUI 进程内托管（Honor 用 HnQSBottomSheet 呈现），
 *   内容不出进程；设备中心全屏页是别的进程的 Activity，
 *   窗口归其自身与 WM 管，SystemUI 侧 hook 无法把它改造成
 *   进程内详情浮窗——#2（改半屏）架构上做不了，本功能只
 *   修 #1 的返回落点。
 *
 * 修法（全程只在 SystemUI 进程内，不碰其它磁贴）：
 * 1. hook 上述 startSuperDevice(FrameLayout, Intent)：开关
 *    开时记下目标包名并「布防」，打一行日志；
 * 2. 布防期间主线程每 400ms 轮询任务列表（优先反射
 *    ActivityTaskManager.getTasks，兜底
 *    ActivityManager.getRunningTasks；字段一律反射读，
 *    不依赖 SDK 桩签名）：目标包的任务出现即记 taskId；
 * 3. 目标任务消失、且消失前它在顶层或刚离开顶层不久
 *    （10 秒宽限，区分「按返回退出」与「按 Home 切走后
 *    又在最近任务里划掉」）→ 延迟 200ms 调
 *    StatusBarManager.expandSettingsPanel() 重新展开控制
 *    中心（MagicOS 上即控制中心，与 LibraryPlus 在
 *    hiboard 进程内同款调用实证），打一行日志后撤防。
 *    按 Home 切走时任务还在、不会误触发；布防 15 分钟
 *    超时自动撤防。
 *
 * 开关：设置页「设备中心退出返回控制中心」默认开，经
 * stamp 第 13 行传值、免强停切换（读法与 CarrierHider
 * 的 mtime 缓存同款）。全路径 try-catch，只写日志，绝不
 * 让 SystemUI 崩；hook 点找不到时只记一行、功能静默闲置。
 */
object DeviceCenterReturn {

    private const val LISTENER_CLASS_NAME =
        "com.android.systemui.superdevice.SuperDevicePanelController\$3\$1"

    private const val POLL_MS = 400L
    private const val ARM_TIMEOUT_MS = 15 * 60 * 1000L
    private const val NEVER_SEEN_TIMEOUT_MS = 5_000L
    private const val OFF_TOP_GRACE_MS = 10_000L
    private const val EXPAND_DELAY_MS = 200L
    private const val MAX_TASKS = 20

    private lateinit var logFn: (String) -> Unit
    private lateinit var hostClassLoader: ClassLoader

    private val handler = Handler(Looper.getMainLooper())

    // stamp 读取缓存：按文件 mtime 决定是否重读（与 CarrierHider 同款）
    private var stampCacheMtime = -1L
    private var stampCache: StampStore.Stamp? = null

    /** 当前开关：stamp 缺失/无第 13 行时按默认开（与设置页默认一致）。 */
    private fun featureEnabled(): Boolean {
        val mtime = StampStore.stampMtime()
        if (mtime != stampCacheMtime) {
            stampCacheMtime = mtime
            stampCache = StampStore.readStamp()
        }
        return stampCache?.deviceCenterBack ?: true
    }

    // ---- 布防状态（只在主线程读写）----
    private var armedPkg: String? = null
    private var armedAtMs = 0L
    private var armedCtx: Context? = null
    private var seenTaskId = -1
    private var offTopSinceMs = 0L
    private var pollRunning = false

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, log: (String) -> Unit) {
        logFn = log
        hostClassLoader = lpparam.classLoader
        try {
            val cls = XposedHelpers.findClassIfExists(LISTENER_CLASS_NAME, lpparam.classLoader)
            if (cls == null) {
                logFn("device-center return: listener class not found, feature idle")
                return
            }
            XposedHelpers.findAndHookMethod(
                cls, "startSuperDevice",
                FrameLayout::class.java, Intent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        try {
                            onExpand(param)
                        } catch (t: Throwable) {
                            logFn(
                                "device-center expand hook failed: " +
                                    "${t.javaClass.name}: ${t.message}"
                            )
                        }
                    }
                }
            )
            logFn("device-center return: hook installed (SuperDevicePanelController startSuperDevice)")
        } catch (t: Throwable) {
            logFn("device-center return install failed: ${t.javaClass.name}: ${t.message}")
        }
    }

    /** 设备中心展开（startSuperDevice 被调用）：开关开则布防。 */
    private fun onExpand(param: XC_MethodHook.MethodHookParam) {
        val intent = param.args.getOrNull(1) as? Intent ?: return
        if (!featureEnabled()) {
            logFn("device-center expand seen, feature off, not arming: $intent")
            return
        }
        val pkg = intent.component?.packageName ?: intent.`package`
        if (pkg.isNullOrEmpty()) {
            logFn("device-center expand: intent without package, not arming: $intent")
            return
        }
        val ctx = (param.args.getOrNull(0) as? View)?.context ?: appContext()
        if (ctx == null) {
            logFn("device-center expand: no context available, not arming")
            return
        }
        armedPkg = pkg
        armedAtMs = System.currentTimeMillis()
        armedCtx = ctx
        seenTaskId = -1
        offTopSinceMs = 0L
        logFn(
            "device-center expand: armed pkg=$pkg " +
                "component=${intent.component?.flattenToShortString()} action=${intent.action}"
        )
        startPolling()
    }

    private fun appContext(): Context? = try {
        val at = XposedHelpers.findClass("android.app.ActivityThread", hostClassLoader)
        XposedHelpers.callStaticMethod(at, "currentApplication") as? Context
    } catch (t: Throwable) {
        null
    }

    private fun disarm(reason: String) {
        if (armedPkg != null) {
            logFn("device-center return: disarm ($reason)")
        }
        armedPkg = null
        armedCtx = null
        seenTaskId = -1
        offTopSinceMs = 0L
    }

    private fun startPolling() {
        if (pollRunning) return
        pollRunning = true
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            try {
                pollOnce()
            } catch (t: Throwable) {
                logFn("device-center poll failed: ${t.javaClass.name}: ${t.message}")
            }
            if (armedPkg != null) {
                handler.postDelayed(this, POLL_MS)
            } else {
                pollRunning = false
            }
        }
    }

    private data class TaskSnapshot(
        val taskId: Int,
        val top: ComponentName?,
        val base: ComponentName?,
    )

    /**
     * 当前任务快照（顶层在前）。两条取数路任一可用即可：
     * 反射 ActivityTaskManager.getTasks（扫同名方法、首参为
     * int 的那个，其余参数按类型填默认值），或
     * ActivityManager.getRunningTasks 兜底。字段一律反射读，
     * 不依赖 SDK 桩里 TaskInfo 的签名。
     */
    private fun snapshotTasks(ctx: Context): List<TaskSnapshot>? {
        try {
            val atmClass = XposedHelpers.findClass("android.app.ActivityTaskManager", hostClassLoader)
            val service = XposedHelpers.callStaticMethod(atmClass, "getService")
            if (service != null) {
                val method = service.javaClass.methods.firstOrNull { m ->
                    m.name == "getTasks" && m.parameterTypes.isNotEmpty() &&
                        (m.parameterTypes[0] == Int::class.javaPrimitiveType ||
                            m.parameterTypes[0] == Integer::class.java)
                }
                if (method != null) {
                    // AIDL 代理类本身非 public，反射调用前先放开
                    method.isAccessible = true
                    val args = arrayOfNulls<Any>(method.parameterTypes.size)
                    method.parameterTypes.forEachIndexed { idx, type ->
                        args[idx] = when {
                            idx == 0 -> MAX_TASKS
                            type == Boolean::class.javaPrimitiveType -> false
                            type == Int::class.javaPrimitiveType -> 0
                            type == Long::class.javaPrimitiveType -> 0L
                            else -> null
                        }
                    }
                    @Suppress("UNCHECKED_CAST")
                    val raw = method.invoke(service, *args) as? List<*>
                    if (raw != null) return raw.mapNotNull { toSnapshot(it) }
                }
            }
        } catch (t: Throwable) {
            logFn("device-center tasks via ActivityTaskManager failed: ${t.javaClass.name}: ${t.message}")
        }
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? android.app.ActivityManager ?: return null
            @Suppress("DEPRECATION")
            am.getRunningTasks(MAX_TASKS)?.mapNotNull { toSnapshot(it) }
        } catch (t: Throwable) {
            logFn("device-center tasks via ActivityManager failed: ${t.javaClass.name}: ${t.message}")
            null
        }
    }

    private fun toSnapshot(task: Any?): TaskSnapshot? {
        if (task == null) return null
        return try {
            val top = XposedHelpers.getObjectField(task, "topActivity") as? ComponentName
            val base = XposedHelpers.getObjectField(task, "baseActivity") as? ComponentName
            val id = try {
                XposedHelpers.getIntField(task, "taskId")
            } catch (t: Throwable) {
                XposedHelpers.getIntField(task, "id")
            }
            TaskSnapshot(id, top, base)
        } catch (t: Throwable) {
            null
        }
    }

    private fun pollOnce() {
        val pkg = armedPkg ?: return
        val ctx = armedCtx ?: return
        val now = System.currentTimeMillis()
        if (now - armedAtMs > ARM_TIMEOUT_MS) {
            disarm("timeout 15min")
            return
        }
        val tasks = snapshotTasks(ctx) ?: return
        val mine = tasks.firstOrNull { it.top?.packageName == pkg || it.base?.packageName == pkg }
        if (mine != null) {
            if (seenTaskId != mine.taskId) {
                seenTaskId = mine.taskId
                logFn(
                    "device-center task seen: id=${mine.taskId} " +
                        "top=${mine.top?.flattenToShortString()}"
                )
            }
            val isTop = tasks.firstOrNull()?.taskId == mine.taskId
            if (isTop) {
                offTopSinceMs = 0L
            } else if (offTopSinceMs == 0L) {
                offTopSinceMs = now
            }
            return
        }
        // 目标任务已不在列表里
        if (seenTaskId == -1) {
            if (now - armedAtMs > NEVER_SEEN_TIMEOUT_MS) {
                disarm("task never appeared for pkg=$pkg")
            }
            return
        }
        val offTopFor = if (offTopSinceMs == 0L) 0L else now - offTopSinceMs
        val goneTaskId = seenTaskId
        if (offTopFor <= OFF_TOP_GRACE_MS) {
            val topNow = tasks.firstOrNull()?.top?.flattenToShortString()
            disarm("task $goneTaskId exited")
            logFn(
                "device-center exited (task=$goneTaskId, topNow=$topNow), " +
                    "re-expanding control center"
            )
            handler.postDelayed({ expandControlCenter(ctx) }, EXPAND_DELAY_MS)
        } else {
            disarm("task $goneTaskId removed after ${offTopFor}ms off-top, treating as user moved on")
        }
    }

    /** 重新展开控制中心：StatusBarManager.expandSettingsPanel（MagicOS 上即控制中心）。 */
    private fun expandControlCenter(ctx: Context) {
        try {
            val sbm = ctx.getSystemService(Context.STATUS_BAR_SERVICE) ?: run {
                logFn("device-center return: no StatusBarManager, expand skipped")
                return
            }
            val m = sbm.javaClass.getMethod("expandSettingsPanel")
            m.invoke(sbm)
            logFn("device-center return: expandSettingsPanel called")
        } catch (t: Throwable) {
            logFn("device-center return expand failed: ${t.javaClass.name}: ${t.message}")
        }
    }
}
