package io.github.yuxiximyxx.shadeclock

import android.app.Activity
import android.content.Intent
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import kotlin.random.Random

/**
 * 设备中心退出信号的跨进程常量（发送侧在控制中心进程、
 * 接收侧在 SystemUI 进程，两边共用这一份定义）。
 */
object DeviceCenterSignal {
    /** 设备中心页开始 finish 时发给 SystemUI 的显式广播。 */
    const val ACTION = "io.github.yuxiximyxx.shadeclock.action.DEVICE_CENTER_EXITING"

    /** 广播发出时刻（System.currentTimeMillis），接收侧做布防期新鲜度校验。 */
    const val EXTRA_TS = "ts"

    /** 每次发送随机生成的一次性令牌，只用于日志对账与去重观察。 */
    const val EXTRA_NONCE = "nonce"

    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    const val TARGET_PACKAGE = "com.hihonor.controlcenter"

    /**
     * 设备中心全屏页的 Activity 类名：v2.0.40 真机日志
     * resolveActivity 定死为
     * com.hihonor.controlcenter/com.hihonor.controlviewnew.
     * NewControlHomeActivity。
     */
    const val TARGET_ACTIVITY = "com.hihonor.controlviewnew.NewControlHomeActivity"
}

/**
 * 设备中心退出返回控制中心——第 4 次迭代（v2.0.42）的
 * 最早信号发送侧，装在 com.hihonor.controlcenter 进程。
 *
 * 为什么需要这一侧：v2.0.41 的事件路（SystemUI 侧
 * onTaskRemoved）已把延迟压到最小，小乐真机仍反馈
 * 「还是会闪一下」——onTaskRemoved 触发时页面退出
 * 转场已近完成、桌面已经露出来了，再展开面板必然
 * 慢一拍。要抢到转场开始那一刻，信号必须来自设备
 * 中心页自己开始 finish 的瞬间，即它 onPause 且
 * isFinishing() 为真的一刻。
 *
 * 落法：
 * - hook 本进程 android.app.Activity.onPause（过滤
 *   thisObject 类名 == NewControlHomeActivity，别的
 *   Activity 只付一次字符串比较的代价）；
 * - isFinishing() 为假（被别的页面盖住、按 Home 切
 *   走等）一律不发；为真才发显式广播（setPackage 到
 *   com.android.systemui），带发送时刻 ts 与一次性
 *   nonce。SystemUI 侧 DeviceCenterReturn 处于布防态
 *   且 ts 在布防期内才受理，受理后立刻
 *   expandSettingsPanel——面板展开动画与页面退出
 *   转场全程重叠，目标是桌面一帧不露。
 * - 开关（stamp 第 13 行，与 SystemUI 侧同一个
 *   deviceCenterBack）在这边也查一次：关了就不发，
 *   与 SystemUI 侧「关了不布防」双重门控。
 * - 从设备中心里再跳别的页面时本页 onPause 但不
 *   finishing，不触发；本页是该应用的首页，子页返回
 *   回到本页、本页不 finish，也不受影响。
 *
 * 全路径 try-catch，只写日志，绝不让控制中心进程崩；
 * 目标类找不到时只记一行、本侧静默闲置（SystemUI
 * 侧的事件/轮询两路仍在）。
 */
object DeviceCenterPauseSignal {

    fun install(lpparam: XC_LoadPackage.LoadPackageParam, log: (String) -> Unit) {
        try {
            val target = XposedHelpers.findClassIfExists(
                DeviceCenterSignal.TARGET_ACTIVITY, lpparam.classLoader
            )
            if (target == null) {
                log(
                    "device-center pause signal: target activity " +
                        "${DeviceCenterSignal.TARGET_ACTIVITY} not found, sender idle"
                )
                return
            }
            val activityClass = XposedHelpers.findClass("android.app.Activity", lpparam.classLoader)
            XposedHelpers.findAndHookMethod(
                activityClass, "onPause",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            onActivityPause(param.thisObject, log)
                        } catch (t: Throwable) {
                            log(
                                "device-center pause signal check failed: " +
                                    "${t.javaClass.name}: ${t.message}"
                            )
                        }
                    }
                }
            )
            log(
                "device-center pause signal: sender installed in " +
                    "${DeviceCenterSignal.TARGET_PACKAGE} (target=${DeviceCenterSignal.TARGET_ACTIVITY})"
            )
        } catch (t: Throwable) {
            log("device-center pause signal install failed: ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun onActivityPause(thisObject: Any?, log: (String) -> Unit) {
        val activity = thisObject as? Activity ?: return
        if (activity.javaClass.name != DeviceCenterSignal.TARGET_ACTIVITY) return
        if (!activity.isFinishing) return
        // 开关与 SystemUI 侧同源（stamp 第 13 行）；这是低频
        // 事件（真退出才走到），直读文件、不做缓存。
        val enabled = try {
            StampStore.readStamp()?.deviceCenterBack ?: true
        } catch (t: Throwable) {
            true
        }
        if (!enabled) {
            log("device-center pause signal: finishing seen but feature off, not sending")
            return
        }
        val ts = System.currentTimeMillis()
        val nonce = Random.nextLong()
        val intent = Intent(DeviceCenterSignal.ACTION)
            .setPackage(DeviceCenterSignal.SYSTEMUI_PACKAGE)
            .putExtra(DeviceCenterSignal.EXTRA_TS, ts)
            .putExtra(DeviceCenterSignal.EXTRA_NONCE, nonce)
        activity.sendBroadcast(intent)
        log("device-center pause signal: sent to SystemUI (ts=$ts nonce=$nonce)")
    }
}
