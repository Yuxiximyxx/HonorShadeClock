package io.github.yuxiximyxx.shadeclock

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 设备中心退出返回控制中心（v2.0.39 立项；新功能迭代，
 * 先在独立版做、验通后再合进魔方）。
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
 *    开时定出目标包名并「布防」，打一行日志；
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
 * 第 2 次迭代（v2.0.40）定案与修法：
 * - v2.0.39 真机日志（shadeclock_probe_0_ukex.log，
 *   v2.0.39 会话、hook installed 在位、三次展开尝试齐全）
 *   显示断点在布防第一环：真机传进来的 intent 是隐式
 *   intent —— 只有 action=honor.action.control_home，
 *   component 与 package 均为 null（另带 extras），v1 的
 *   布防条件要求 intent 自带包名，三次全部走
 *   「intent without package, not arming」、从未布防，
 *   后面的轮询/重展开根本没机会跑。hook 命中与开关
 *   下发均已由日志证伪无责（not arming 分支在开关
 *   检查之后）。
 * - 本版把「定包名」改成一条解析链：component →
 *   package → PackageManager.resolveActivity（解析器/
 *   选择器命中视为未定）→ extras 扫描（ComponentName
 *   值、或能被 PackageManager 证实存在的包名字符串）。
 *   展开时先无条件打一行 intent 全量转储（action/
 *   component/package/flags/extras 键值摘要），下一轮
 *   日志能直接看出定包走的是哪一环。
 * - 解析链全空时降级「泛布防」：记下布防时刻的顶层
 *   任务作基线，随后轮询中第一个换上来的非 SystemUI、
 *   非基线的新顶层任务即捕获为设备中心任务（日志
 *   device-center target captured via task stack），
 *   之后走与定包名相同的退出判定。10 秒内无新顶层
 *   任务出现则撤防并留日志。
 *
 * 第 3 次迭代（v2.0.41）定案与修法（只改时序，不改判定）：
 * - v2.0.40 真机日志（shadeclock_probe_0_gaoz.log）显示
 *   回面板链已全通（armed via=resolve → task seen →
 *   exited → expandSettingsPanel called），但小乐反馈
 *   「先到桌面再打开控制中心」：v2 的退出观测是 400ms
 *   轮询任务消失 + 200ms 人为延迟，任务消失后最坏再等
 *   约 600ms 才发出展开调用，而设备中心页的退出转场
 *   早已结束、桌面完整露出来了，闪烁肉眼可见。
 *   （注：探针日志行本身不带墙钟时间戳，间隔只能按
 *   机制上界对齐：400ms 轮询 + 200ms 延迟。）
 * - 本版换事件型信号：本机 SystemUI dex 已核实存在
 *   com.android.systemui.shared.system.
 *   TaskStackChangeListeners$Impl（extends
 *   android.app.TaskStackListener），其
 *   onTaskRemoved(int) 是 ATMS 在任务被移除那一刻的
 *   回调分发点。hook 它：被盯的 taskId 被移除 →
 *   立刻（无延迟）走与轮询相同的退出判定并调
 *   expandSettingsPanel，让面板展开动画与页面退出
 *   转场重叠，桌面不露出来。信号到展开调用的耗时
 *   打一行 device-center timing 日志。
 * - 轮询保留作兜底（事件 hook 装不上、或 Impl 未向
 *   ATMS 注册收不到回调时），间隔 400→150ms，且
 *   轮询检出退出时也去掉 200ms 延迟、直接展开。
 * - 防误触语义不变：按 Home 切走任务还在、不触发；
 *   离顶层超 10 秒宽限后被移除视为用户已走开、不
 *   展开；布防 15 分钟超时撤防保留。
 *
 * 第 4 次迭代（v2.0.42）定案与修法（再抢一个信号位）：
 * - v2.0.41 真机反馈：事件路已通、延迟已压到最小，
 *   退出时「还是会闪一下」桌面。根源：onTaskRemoved
 *   触发时页面退出转场已近完成、桌面已经露出来了，
 *   再展开面板必然慢一拍——信号必须来自设备中心页
 *   自己开始 finish 的瞬间，而不是任务被移除时。
 * - 本版新增最早信号（主路）：模块作用域新增
 *   com.hihonor.controlcenter（目标已由 v2.0.40 日志
 *   定死：设备中心页是该包的
 *   com.hihonor.controlviewnew.NewControlHomeActivity，
 *   armed via=resolve）。该进程内的发送侧
 *   DeviceCenterPauseSignal 在目标页 onPause 且
 *   isFinishing() 为真时立刻发显式广播（setPackage
 *   到 SystemUI，带发送时刻 ts 与一次性 nonce）；
 *   本侧在首次布防时懒注册导出接收器，收到后校验
 *   布防态与 ts 新鲜度（ts 不早于布防时刻 1 秒、
 *   不晚于当下 1 秒），合格即走 fireExit(source=
 *   "pause") 立刻展开——面板展开动画与页面退出
 *   转场全程重叠，目标桌面一帧不露。timing 行的
 *   pause 路耗时从广播发出算起（含跨进程传递）。
 * - 防误触：isFinishing 为假一律不发（发送侧把
 *   关）；广播过期/未布防一律不理；布防后 5 秒内
 *   轮询始终没见过目标任务、却收到 pause 信号的，
 *   视为可疑（多半是用户早已走开后在最近任务里
 *   划掉）不予受理；fireExit 内的离顶层宽限判定
 *   对 pause 路同样生效（信号到达时页面尚在顶层，
 *   offTopFor=0 正常通过）。
 * - 事件（onTaskRemoved）与轮询两路兜底全部保留，
 *   三路共用 fireExit 与同一套防误触语义。
 *
 * 开关：设置页「设备中心退出返回控制中心」默认开，经
 * stamp 第 13 行传值、免强停切换（读法与 CarrierHider
 * 的 mtime 缓存同款）。全路径 try-catch，只写日志，绝不
 * 让 SystemUI 崩；hook 点找不到时只记一行、功能静默闲置。
 */
object DeviceCenterReturn {

    private const val LISTENER_CLASS_NAME =
        "com.android.systemui.superdevice.SuperDevicePanelController\$3\$1"

    private const val TASK_LISTENERS_IMPL_CLASS_NAME =
        "com.android.systemui.shared.system.TaskStackChangeListeners\$Impl"

    // 第 3 次迭代：轮询降为兜底，间隔 400→150ms；退出检出不再人为延迟
    private const val POLL_MS = 150L
    private const val ARM_TIMEOUT_MS = 15 * 60 * 1000L
    private const val NEVER_SEEN_TIMEOUT_MS = 5_000L
    private const val GENERIC_CAPTURE_TIMEOUT_MS = 10_000L
    private const val OFF_TOP_GRACE_MS = 10_000L
    private const val MAX_TASKS = 20
    private const val SYSTEMUI_PKG = "com.android.systemui"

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
    private var armed = false
    private var armedPkg: String? = null
    private var resolveVia: String = ""
    private var armedAtMs = 0L
    private var armedCtx: Context? = null
    private var seenTaskId = -1
    private var offTopSinceMs = 0L
    private var pollRunning = false
    // 泛布防基线：布防时刻的顶层任务
    private var baselineTopTaskId = -1
    private var baselineTopPkg: String? = null

    // 第 4 次迭代：pause 广播接收器是否已懒注册（进程生命周期内一次）
    private var signalReceiverRegistered = false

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
        installTaskRemovedHook()
    }

    /**
     * 第 3 次迭代的事件型退出信号：hook SystemUI 自己的
     * TaskStackChangeListeners$Impl.onTaskRemoved(int)
     * （本机 dex 已核实存在，签名 (I)V）。ATMS 在任务被
     * 移除那一刻回调到这里，比轮询发现「任务没了」早
     * 一个轮询周期以上。回调在 binder 线程，只取
     * taskId 与信号时刻、post 回主线程处理（状态只在
     * 主线程读写）。hook 装不上时只记一行，轮询兜底。
     */
    private fun installTaskRemovedHook() {
        try {
            val cls = XposedHelpers.findClassIfExists(
                TASK_LISTENERS_IMPL_CLASS_NAME, hostClassLoader
            )
            if (cls == null) {
                logFn("device-center return: TaskStackChangeListeners\$Impl not found, event signal unavailable, polling only")
                return
            }
            XposedHelpers.findAndHookMethod(
                cls, "onTaskRemoved", Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val taskId = param.args.getOrNull(0) as? Int ?: return
                            val signalAtMs = System.currentTimeMillis()
                            handler.post { onTaskRemovedSignal(taskId, signalAtMs) }
                        } catch (t: Throwable) {
                            // 事件入口绝不外抛，只丢这一路信号，轮询仍在
                        }
                    }
                }
            )
            logFn("device-center return: task-removed event hook installed (TaskStackChangeListeners\$Impl)")
        } catch (t: Throwable) {
            logFn("device-center return: task-removed event hook failed: ${t.javaClass.name}: ${t.message}, polling only")
        }
    }

    /** 任务被移除事件（主线程）：被盯的任务刚退出 → 立即走退出判定，无人为延迟。 */
    private fun onTaskRemovedSignal(taskId: Int, signalAtMs: Long) {
        if (!armed) return
        if (seenTaskId != -1) {
            if (taskId == seenTaskId) {
                fireExit(source = "event", signalAtMs = signalAtMs, goneTaskId = taskId)
            }
            return
        }
        // 任务还没被轮询看到就已移除（极快退出）：定包已知且该包任务
        // 确已不在列表里，才把这次移除事件当作它的退出
        val pkg = armedPkg ?: return
        val ctx = armedCtx ?: return
        val tasks = snapshotTasks(ctx) ?: return
        val mine = tasks.firstOrNull { it.top?.packageName == pkg || it.base?.packageName == pkg }
        if (mine == null) {
            fireExit(
                source = "event",
                signalAtMs = signalAtMs,
                goneTaskId = taskId,
                topNow = tasks.firstOrNull()?.top?.flattenToShortString(),
            )
        }
    }

    /**
     * 退出判定与展开（事件/轮询共用）：离顶层在宽限内才展开，
     * 展开调用紧贴信号、无延迟，并打一行 signal→调用 耗时。
     */
    private fun fireExit(source: String, signalAtMs: Long, goneTaskId: Int, topNow: String? = null) {
        val ctx = armedCtx ?: return
        val now = System.currentTimeMillis()
        val offTopFor = if (offTopSinceMs == 0L) 0L else now - offTopSinceMs
        if (offTopFor > OFF_TOP_GRACE_MS) {
            disarm("task $goneTaskId removed after ${offTopFor}ms off-top, treating as user moved on")
            return
        }
        disarm("task $goneTaskId exited")
        logFn(
            "device-center exited (task=$goneTaskId, topNow=$topNow, signal=$source), " +
                "re-expanding control center"
        )
        expandControlCenter(ctx)
        val deltaMs = System.currentTimeMillis() - signalAtMs
        val transitNote = if (source == "pause") {
            " (from broadcast send, cross-process transit included)"
        } else {
            ""
        }
        logFn("device-center timing: signal=$source -> expand call in ${deltaMs}ms$transitNote")
    }

    /**
     * 第 4 次迭代的最早信号接收侧：首次布防时用应用级
     * Context 懒注册一次导出接收器，接控制中心进程里
     * DeviceCenterPauseSignal 发来的显式广播（目标页
     * onPause + isFinishing 的那一刻发出）。注册失败只
     * 记一行，事件/轮询两路兜底不受影响。
     */
    private fun ensureSignalReceiver(ctx: Context) {
        if (signalReceiverRegistered) return
        try {
            val appCtx = ctx.applicationContext ?: ctx
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    try {
                        val ts = intent?.getLongExtra(DeviceCenterSignal.EXTRA_TS, 0L) ?: 0L
                        val nonce = intent?.getLongExtra(DeviceCenterSignal.EXTRA_NONCE, 0L) ?: 0L
                        handler.post { onPauseSignal(ts, nonce) }
                    } catch (t: Throwable) {
                        // 接收入口绝不外抛，丢这一路还有事件/轮询兜底
                    }
                }
            }
            appCtx.registerReceiver(
                receiver,
                IntentFilter(DeviceCenterSignal.ACTION),
                Context.RECEIVER_EXPORTED,
            )
            signalReceiverRegistered = true
            logFn("device-center return: pause-signal receiver registered")
        } catch (t: Throwable) {
            logFn(
                "device-center return: pause-signal receiver register failed: " +
                    "${t.javaClass.name}: ${t.message}"
            )
        }
    }

    /**
     * pause 信号受理（主线程）：必须处于布防态、ts 在
     * 布防期内（不早于布防时刻 1 秒、不晚于当下 1 秒），
     * 且不是「轮询 5 秒都没见过目标任务」的可疑迟到
     * 信号；合格即走共用退出判定 source="pause"，信号
     * 时刻取广播发出时刻，timing 含跨进程传递耗时。
     */
    private fun onPauseSignal(ts: Long, nonce: Long) {
        if (!armed) {
            logFn("device-center pause signal ignored: not armed (nonce=$nonce)")
            return
        }
        val now = System.currentTimeMillis()
        if (ts <= 0L || ts < armedAtMs - 1_000L || ts > now + 1_000L) {
            logFn(
                "device-center pause signal ignored: stale ts=$ts " +
                    "armedAt=$armedAtMs now=$now (nonce=$nonce)"
            )
            return
        }
        if (seenTaskId == -1 && now - armedAtMs > NEVER_SEEN_TIMEOUT_MS) {
            logFn(
                "device-center pause signal ignored: target task never seen " +
                    "in ${NEVER_SEEN_TIMEOUT_MS}ms (nonce=$nonce)"
            )
            return
        }
        logFn("device-center pause signal accepted (nonce=$nonce), firing exit")
        fireExit(
            source = "pause",
            signalAtMs = ts,
            goneTaskId = seenTaskId,
            topNow = "device-center page finishing (pause signal)",
        )
    }

    /** 设备中心展开（startSuperDevice 被调用）：开关开则定包名并布防。 */
    private fun onExpand(param: XC_MethodHook.MethodHookParam) {
        val intent = param.args.getOrNull(1) as? Intent ?: return
        val ctx = (param.args.getOrNull(0) as? View)?.context ?: appContext()
        // 每次展开先无条件转储 intent 全貌，下一轮日志据此看清解析链走向
        logFn(
            "device-center expand: action=${intent.action} component=${intent.component} " +
                "pkg=${intent.`package`} flags=0x${Integer.toHexString(intent.flags)} " +
                "extras={${describeExtras(intent)}}"
        )
        if (!featureEnabled()) {
            logFn("device-center expand seen, feature off, not arming")
            return
        }
        if (ctx == null) {
            logFn("device-center expand: no context available, not arming")
            return
        }
        // 定包名解析链：component → package → resolveActivity → extras 扫描
        var pkg: String? = intent.component?.packageName
        var via = "component"
        if (pkg.isNullOrEmpty()) {
            pkg = intent.`package`
            via = "package"
        }
        if (pkg.isNullOrEmpty()) {
            pkg = pkgFromResolve(intent, ctx)
            if (!pkg.isNullOrEmpty()) via = "resolve"
        }
        if (pkg.isNullOrEmpty()) {
            val fromExtras = pkgFromExtras(intent, ctx)
            if (fromExtras != null) {
                pkg = fromExtras.first
                via = fromExtras.second
            }
        }
        armed = true
        armedAtMs = System.currentTimeMillis()
        armedCtx = ctx
        seenTaskId = -1
        offTopSinceMs = 0L
        if (!pkg.isNullOrEmpty()) {
            armedPkg = pkg
            resolveVia = via
            baselineTopTaskId = -1
            baselineTopPkg = null
            logFn("device-center expand: armed pkg=$pkg via=$via")
        } else {
            // 泛布防：记基线顶层任务，等轮询捕获新顶层任务
            armedPkg = null
            resolveVia = "generic"
            val top = snapshotTasks(ctx)?.firstOrNull()
            baselineTopTaskId = top?.taskId ?: -1
            baselineTopPkg = top?.top?.packageName ?: top?.base?.packageName
            logFn(
                "device-center expand: no package resolved, armed generic; " +
                    "baseline top task=$baselineTopTaskId pkg=$baselineTopPkg"
            )
        }
        ensureSignalReceiver(ctx)
        startPolling()
    }

    /** extras 摘要（键=值类型/短值），仅供日志定案，截断防刷屏。 */
    @Suppress("DEPRECATION")
    private fun describeExtras(intent: Intent): String {
        val extras = try {
            intent.extras
        } catch (t: Throwable) {
            null
        } ?: return "none"
        val sb = StringBuilder()
        try {
            for (key in extras.keySet()) {
                if (sb.isNotEmpty()) sb.append(", ")
                val v = try {
                    extras.get(key)
                } catch (t: Throwable) {
                    null
                }
                sb.append(key).append('=')
                sb.append(
                    when (v) {
                        null -> "null"
                        is ComponentName -> "Component(${v.flattenToShortString()})"
                        is String -> "\"$v\""
                        else -> v.javaClass.simpleName
                    }
                )
                if (sb.length > 400) {
                    sb.append(", ...")
                    break
                }
            }
        } catch (t: Throwable) {
            sb.append("<dump failed: ${t.javaClass.simpleName}>")
        }
        return sb.toString()
    }

    /** 用 PackageManager 解析隐式 intent 的落点包名；命中解析器/选择器视为未定。 */
    private fun pkgFromResolve(intent: Intent, ctx: Context): String? {
        return try {
            val ri = ctx.packageManager.resolveActivity(intent, 0) ?: return null
            val ai = ri.activityInfo ?: return null
            val clsName = ai.name ?: ""
            if (clsName.contains("ResolverActivity") || clsName.contains("ChooserActivity")) {
                logFn("device-center expand: resolveActivity hit resolver ($clsName), ignoring")
                return null
            }
            val pkg = ai.packageName
            logFn("device-center expand: resolveActivity -> $pkg/$clsName")
            pkg
        } catch (t: Throwable) {
            logFn(
                "device-center expand: resolveActivity failed: " +
                    "${t.javaClass.name}: ${t.message}"
            )
            null
        }
    }

    /** extras 里找目标包名：ComponentName 值，或能被 PM 证实存在的包名字符串。 */
    @Suppress("DEPRECATION")
    private fun pkgFromExtras(intent: Intent, ctx: Context): Pair<String, String>? {
        val extras = try {
            intent.extras
        } catch (t: Throwable) {
            null
        } ?: return null
        try {
            for (key in extras.keySet()) {
                val v = try {
                    extras.get(key)
                } catch (t: Throwable) {
                    null
                } ?: continue
                when (v) {
                    is ComponentName -> return v.packageName to "extras[$key]"
                    is String -> if (looksLikeInstalledPackage(v, ctx)) {
                        return v to "extras[$key]"
                    }
                }
            }
        } catch (t: Throwable) {
            logFn("device-center expand: extras scan failed: ${t.javaClass.name}: ${t.message}")
        }
        return null
    }

    private fun looksLikeInstalledPackage(s: String, ctx: Context): Boolean {
        if (!s.contains('.') || s.contains(' ') || s.contains('/') || s.contains(':')) {
            return false
        }
        return try {
            @Suppress("DEPRECATION")
            ctx.packageManager.getPackageInfo(s, 0)
            true
        } catch (t: Throwable) {
            false
        }
    }

    private fun appContext(): Context? = try {
        val at = XposedHelpers.findClass("android.app.ActivityThread", hostClassLoader)
        XposedHelpers.callStaticMethod(at, "currentApplication") as? Context
    } catch (t: Throwable) {
        null
    }

    private fun disarm(reason: String) {
        if (armed) {
            logFn("device-center return: disarm ($reason)")
        }
        armed = false
        armedPkg = null
        armedCtx = null
        resolveVia = ""
        seenTaskId = -1
        offTopSinceMs = 0L
        baselineTopTaskId = -1
        baselineTopPkg = null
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
            if (armed) {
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
        if (!armed) return
        val ctx = armedCtx ?: return
        val now = System.currentTimeMillis()
        if (now - armedAtMs > ARM_TIMEOUT_MS) {
            disarm("timeout 15min")
            return
        }
        val tasks = snapshotTasks(ctx) ?: return
        var pkg = armedPkg
        if (pkg == null) {
            // 泛布防待捕获：第一个换上来的新顶层任务（非 SystemUI、非基线）即目标
            val top = tasks.firstOrNull()
            val topPkg = top?.top?.packageName ?: top?.base?.packageName
            if (top != null && top.taskId != baselineTopTaskId &&
                topPkg != null && topPkg != SYSTEMUI_PKG && topPkg != baselineTopPkg
            ) {
                armedPkg = topPkg
                resolveVia = "taskstack"
                pkg = topPkg
                logFn(
                    "device-center target captured via task stack: pkg=$topPkg " +
                        "task=${top.taskId} top=${top.top?.flattenToShortString()}"
                )
            } else {
                if (now - armedAtMs > GENERIC_CAPTURE_TIMEOUT_MS) {
                    disarm("generic arm: no new top task appeared")
                }
                return
            }
        }
        val mine = tasks.firstOrNull { it.top?.packageName == pkg || it.base?.packageName == pkg }
        if (mine != null) {
            if (seenTaskId != mine.taskId) {
                seenTaskId = mine.taskId
                logFn(
                    "device-center task seen: id=${mine.taskId} via=$resolveVia " +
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
        // 轮询检出退出（兜底路径）：同样无延迟，走共用判定；
        // signal 时刻记检出当下，耗时即检出→调用的本地开销，
        // 真正的滞后在轮询间隔本身（见文件头第 3 次迭代注）
        fireExit(
            source = "poll",
            signalAtMs = now,
            goneTaskId = seenTaskId,
            topNow = tasks.firstOrNull()?.top?.flattenToShortString(),
        )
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
