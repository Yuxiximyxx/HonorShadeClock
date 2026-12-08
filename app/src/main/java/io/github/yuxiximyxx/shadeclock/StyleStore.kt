package io.github.yuxiximyxx.shadeclock

import android.content.Context
import io.github.yuxiximyxx.shadeclock.theme.ThemePackage
import io.github.yuxiximyxx.shadeclock.theme.ThemeParser
import java.io.File
import java.util.zip.ZipFile

/**
 * 点击切换型主题的「当前样式索引」落盘通道（v2.0.43）。
 *
 * 这类主题在真锁屏上靠点选面板/点击切换样式，选中值活在
 * 锁屏引擎的变量里；本模块不执行命令，选中状态必须自己存：
 * 每个主题一份小文件 style-<themeId>.txt，放在与 stamp.txt
 * 相同的公共目录（Download/HonorShadeClock/），内容就是一
 * 个整数序号（第几套、0 起）。按主题各记各的，与偏移/星期
 * 编号模式同口径。
 *
 * 两侧读写路径与 stamp 一致：SystemUI 侧（覆盖层点击切换的
 * 发生地）用普通文件 IO 直读直写；设置 App 侧走 MediaStore
 * 合规路径（PublicStore）。不进 stamp.txt：索引是高频小变
 * 量、且点击发生在 SystemUI 侧，让它倒灌戳记会把戳记的时
 * 间戳语义搅乱；设置侧改索引时照旧重写一次戳记，覆盖层随
 * 戳记变更重跑挂载同步、顺带把 sidecar 的新值读进来（见
 * HeaderOverlay 的挂载同步），下拉侧改索引则即时生效并落
 * 盘，设置页下次打开时读到的是同一个文件。
 */
object StyleStore {

    private fun fileName(themeId: String): String = "style-$themeId.txt"

    private val FILE_NAME = Regex("""style-.+\.txt""")

    // ---- SystemUI 侧（普通文件 IO）----

    /** 读某主题的样式序号；无文件/内容损坏返回 0（第一套）。 */
    fun readIndex(themeId: String): Int {
        if (themeId.isEmpty()) return 0
        return try {
            File(StampStore.BASE_DIR, fileName(themeId))
                .readText().trim().toIntOrNull() ?: 0
        } catch (t: Throwable) {
            0
        }
    }

    /** 写某主题的样式序号（覆盖层点击切换时调用）。尽力而为，不抛。 */
    fun writeIndex(themeId: String, index: Int) {
        if (themeId.isEmpty()) return
        try {
            File(StampStore.BASE_DIR, fileName(themeId))
                .writeText(index.toString())
        } catch (t: Throwable) {
            // 落盘失败只影响重启后的记忆，本次渲染已即时切换
        }
    }

    // ---- 设置 App 侧（MediaStore 合规路径）----

    /** 读某主题的样式序号；读不到返回 0。调用方需在 IO 线程执行。 */
    fun readIndex(context: Context, themeId: String): Int {
        if (themeId.isEmpty()) return 0
        val name = fileName(themeId)
        val file = PublicStore.listOwnFiles(context, StampStore.STAMP_REL_DIR, FILE_NAME)
            .firstOrNull { it.fullPath.substringAfterLast('/') == name }
            ?: return 0
        val data = PublicStore.readOwnFile(context, file.uri) ?: return 0
        return data.toString(Charsets.UTF_8).trim().toIntOrNull() ?: 0
    }

    /** 写某主题的样式序号；返回是否落盘成功。调用方需在 IO 线程执行。 */
    fun writeIndex(context: Context, themeId: String, index: Int): Boolean {
        if (themeId.isEmpty()) return false
        return PublicStore.writeFile(
            context, StampStore.STAMP_REL_DIR, fileName(themeId),
            index.toString().toByteArray(Charsets.UTF_8),
        )
    }

    /** 删某主题的样式索引文件（删主题时清理，免得留孤儿）。 */
    fun deleteIndex(context: Context, themeId: String) {
        if (themeId.isEmpty()) return
        val name = fileName(themeId)
        for (f in PublicStore.listOwnFiles(context, StampStore.STAMP_REL_DIR, FILE_NAME)) {
            if (f.fullPath.substringAfterLast('/') == name) {
                PublicStore.deleteFile(context, f.uri)
            }
        }
    }

    /**
     * 数某主题有几套可切换样式（0 = 不是点击切换型主题）。
     * 设置页判断要不要出「时钟样式」行用：在 IO 线程把主题
     * 包经 MediaStore 复制到 cache 临时文件后走与渲染侧完全
     * 相同的解析（ThemeParser），口径不会两张皮；旧版解压
     * 目录形态的主题直接读其 manifest.xml 字节解析。任何一
     * 环失败按 0 处理（不出样式行，主题其余功能不受影响）。
     */
    fun styleCount(context: Context, themeId: String): Int {
        if (themeId.isEmpty()) return 0
        return try {
            val files = PublicStore.listFiles(
                context, "${StampStore.THEMES_REL_DIR}/$themeId",
            )
            val pkg = files.firstOrNull {
                it.fullPath.endsWith("/" + StampStore.THEME_PACKAGE_NAME)
            }
            if (pkg != null) {
                val tmp = File(
                    context.cacheDir,
                    "theme_styleprobe_${themeId.hashCode()}.zip",
                )
                try {
                    val input = context.contentResolver.openInputStream(pkg.uri)
                        ?: return 0
                    input.use { ins ->
                        tmp.outputStream().use { out -> ins.copyTo(out) }
                    }
                    ZipFile(tmp).use { zip ->
                        val prefix = ThemePackage.lockscreenPrefix(zip) ?: return 0
                        val entry = zip.getEntry(prefix + "manifest.xml") ?: return 0
                        val bytes = zip.getInputStream(entry).readBytes()
                        ThemeParser.parse(bytes)?.styleSet?.values?.size ?: 0
                    }
                } finally {
                    tmp.delete()
                }
            } else {
                // 旧解压目录：manifest.xml 就在主题目录根下
                val manifest = files.firstOrNull {
                    it.fullPath.endsWith("/manifest.xml")
                } ?: return 0
                val bytes = PublicStore.readOwnFile(context, manifest.uri) ?: return 0
                ThemeParser.parse(bytes)?.styleSet?.values?.size ?: 0
            }
        } catch (t: Throwable) {
            0
        }
    }
}
