package io.github.yuxiximyxx.shadeclock.theme

import java.time.LocalDate
import kotlin.math.floor

/** 农历换算结果（由 ThemeRenderer 用 ICU ChineseCalendar 填，纯数据）。 */
data class LunarDate(
    val year: Int,
    val month: Int, // 1-12
    val day: Int, // 1-30
    val isLeapMonth: Boolean,
)

/**
 * 农历拼串、干支与节气的纯逻辑（v2.0.47）。
 *
 * 语义依据 MAML 日期格式表（华为动态引擎与 MAML 同源，其官方
 * DateTime 文档的格式字符体系与此一致；华为官方英文文档的
 * DateTime 页只列了常用字符、未列农历这一组）：
 *  - N    农历月简称（正/二/…/冬/腊，闰月加「闰」前缀）
 *  - NN   干支月（如 庚子）
 *  - NNN  农历月全名+日名（如 冬月初一）
 *  - NNNN 同 NNN。规范表记 NNNN 为「完整农历日期+节气」，
 *         但节气另有 t 单独给出；样本主题「补全计划One」
 *         写 format="（NNNNt）"，若 NNNN 自身再带节气，
 *         节气日当天会重复一遍，故 NNNN 只出月日、节气
 *         归 t。此条是按样本反推的口径，存不确定度。
 *  - e    农历日名（初一…三十）
 *  - ee   干支日（如 丁巳）
 *  - t    当日节气名；非节气日为空串
 *  - Y/YY 干支年（如 丙午，v2.0.48）。此行没有单独查到
 *         原始格式表条文，按同族结构反推：NN=干支月、
 *         ee=干支日，年位对应项只能是干支年；且两款真实
 *         主题的用法互证——A26 的「YY年NNNN」与黄历主题
 *         的「YYAA年」（与 NNNN 上下成行、AA 按并列位
 *         读作生肖）都只有读作干支年才成句（「丙午年
 *         冬月初一」）。若读公历年后两位则成「26年冬月
 *         初一」，公历数字与农历月日混排不成口径，且
 *         公历年已有小写 yyyy。故按干支年实现，此条
 *         存不确定度。年界跟 ICU 农历年（春节换年）走，
 *         与 NNNN 同源；与干支月内部用的立春界年干是
 *         两套口径（黄历纪年 vs 四柱推月），不要混改。
 *  - A/AA 生肖（如 马，v2.0.49）。此行没有单独查到原始
 *         格式表条文，按同族结构反推：黄历主题「YYAA
 *         年」里 AA 与干支年并列、只能读作生肖（「丙午
 *         马年」）；此条存不确定度。
 *
 * 农历月/日/闰月由 ICU ChineseCalendar 换算（系统历法数据），
 * 本文件只负责拼串、干支月日与节气日推算，不含 Android 依赖，
 * 可独立离线验算。
 */
object LunarCalendar {

    private val MONTH_SHORT = arrayOf(
        "正", "二", "三", "四", "五", "六",
        "七", "八", "九", "十", "冬", "腊",
    )
    private val MONTH_FULL = arrayOf(
        "正月", "二月", "三月", "四月", "五月", "六月",
        "七月", "八月", "九月", "十月", "冬月", "腊月",
    )
    private const val STEMS = "甲乙丙丁戊己庚辛壬癸"
    private const val BRANCHES = "子丑寅卯辰巳午未申酉戌亥"
    private val CN_NUM = arrayOf("一", "二", "三", "四", "五", "六", "七", "八", "九")

    fun monthShortName(month: Int, leap: Boolean): String =
        (if (leap) "闰" else "") + MONTH_SHORT[(month - 1).coerceIn(0, 11)]

    fun monthFullName(month: Int, leap: Boolean): String =
        (if (leap) "闰" else "") + MONTH_FULL[(month - 1).coerceIn(0, 11)]

    /** 农历日名：初一…初十、十一…十九、二十、廿一…廿九、三十。 */
    fun dayName(day: Int): String = when {
        day in 1..9 -> "初" + CN_NUM[day - 1]
        day == 10 -> "初十"
        day in 11..19 -> "十" + CN_NUM[day - 11]
        day == 20 -> "二十"
        day in 21..29 -> "廿" + CN_NUM[day - 21]
        day == 30 -> "三十"
        else -> day.toString()
    }

    /** NNN/NNNN：农历月全名 + 日名，如「冬月初一」。 */
    fun monthDayName(lunar: LunarDate): String =
        monthFullName(lunar.month, lunar.isLeapMonth) + dayName(lunar.day)

    // ---- 干支年（Y/YY，v2.0.48） ----
    // LunarDate.year 来自 ICU ChineseCalendar 的 YEAR 字段：
    // 六十甲子循环年（1..60，甲子=1，随农历年换年）。取序用
    // floorMod(year-1, 60)：循环年口径直接成立；个别 ICU
    // 实现若返回扩展年（黄帝纪年），其值与循环年同余
    // （扩展年 ≡ 循环年 mod 60，如丙午年扩展 4723、循环 43，
    // 两者代入都得 42 序），同一公式两种口径都对。
    // 锚点：农历 2025 年=乙巳（循环 42）、2026 年=丙午
    // （循环 43）、2024 年=甲辰（循环 41），多源万年历一致；
    // 2026-12-09 在丙午农历年内（2027-02-06 才春节换年）。
    fun ganzhiYear(lunar: LunarDate): String {
        val idx = Math.floorMod(lunar.year - 1, 60)
        return "${STEMS[idx % 10]}${BRANCHES[idx % 12]}"
    }

    // ---- 生肖（A，v2.0.49） ----
    // 「AA=生肖」是既有反推口径（非官方条文）：黄历主题的
    // 「YYAA年」与 A26 的「YY年NNNN」上下成行，AA 与干支年
    // 并列只能读作生肖（「丙午马年」）。地支序与干支年同源
    // （子鼠丑牛寅虎卯兔辰龙巳蛇午马未羊申猴酉鸡戌狗亥猪），
    // 与 ganzhiYear 共用同一 idx。2026 丙午年→马。
    private val ZODIAC = arrayOf(
        "鼠", "牛", "虎", "兔", "龙", "蛇",
        "马", "羊", "猴", "鸡", "狗", "猪",
    )

    fun zodiacAnimal(lunar: LunarDate): String {
        val idx = Math.floorMod(lunar.year - 1, 60)
        return ZODIAC[idx % 12]
    }

    // ---- 干支日 ----
    // 锚点：2026-12-09 为丁巳日（万年历多源一致），
    // 六十甲子序 53（甲子=0）；另以 2026-12-01 己酉（45）、
    // 2026-12-29 丁丑（13）两锚交叉验证过。
    private val GANZHI_DAY_ANCHOR: LocalDate = LocalDate.of(2026, 12, 9)

    fun ganzhiDay(date: LocalDate): String {
        val idx = Math.floorMod(date.toEpochDay() - GANZHI_DAY_ANCHOR.toEpochDay() + 53, 60)
        return "${STEMS[idx % 10]}${BRANCHES[idx % 12]}"
    }

    // ---- 二十四节气（通式寿星公式，21 世纪） ----
    private data class Term(val name: String, val month: Int, val c: Double)

    private val TERMS = listOf(
        Term("小寒", 1, 5.4055), Term("大寒", 1, 20.12),
        Term("立春", 2, 3.87), Term("雨水", 2, 18.73),
        Term("惊蛰", 3, 5.63), Term("春分", 3, 20.646),
        Term("清明", 4, 4.81), Term("谷雨", 4, 20.1),
        Term("立夏", 5, 5.52), Term("小满", 5, 21.04),
        Term("芒种", 6, 5.678), Term("夏至", 6, 21.37),
        Term("小暑", 7, 7.108), Term("大暑", 7, 22.83),
        Term("立秋", 8, 7.5), Term("处暑", 8, 23.13),
        Term("白露", 9, 7.646), Term("秋分", 9, 23.042),
        Term("寒露", 10, 8.318), Term("霜降", 10, 23.438),
        Term("立冬", 11, 7.438), Term("小雪", 11, 22.36),
        Term("大雪", 12, 7.18), Term("冬至", 12, 21.94),
    )

    // 通式的已知例外（年 to 节气名 -> 日修正），均为公开历表核对过的年份。
    private val TERM_DAY_FIXES: Map<Pair<Int, String>, Int> = mapOf(
        (2019 to "小寒") to -1,
        (2021 to "冬至") to -1,
        (2026 to "雨水") to -1,
    )

    /** 某年某节气落在当月的几号（公历）。 */
    fun solarTermDay(year: Int, termIndex: Int): Int {
        val term = TERMS[termIndex]
        val y = year % 100
        var d = floor(y * 0.2422 + term.c).toInt() - (y - 1) / 4
        d += TERM_DAY_FIXES[year to term.name] ?: 0
        return d
    }

    /** 当日节气名；非节气日（或超出公式适用年份）返回 null。 */
    fun solarTermName(date: LocalDate): String? {
        val y = date.year
        if (y !in 2001..2099) return null
        for ((idx, term) in TERMS.withIndex()) {
            if (term.month == date.monthValue && solarTermDay(y, idx) == date.dayOfMonth) {
                return term.name
            }
        }
        return null
    }

    // ---- 干支月（节气月：以十二「节」分界，年干以立春为界） ----
    // （节气在 TERMS 中的下标 -> 月支相对寅的偏移）
    private val JIE_OFFSETS: List<Pair<Int, Int>> = listOf(
        2 to 0,   // 立春 -> 寅
        4 to 1,   // 惊蛰 -> 卯
        6 to 2,   // 清明 -> 辰
        8 to 3,   // 立夏 -> 巳
        10 to 4,  // 芒种 -> 午
        12 to 5,  // 小暑 -> 未
        14 to 6,  // 立秋 -> 申
        16 to 7,  // 白露 -> 酉
        18 to 8,  // 寒露 -> 戌
        20 to 9,  // 立冬 -> 亥
        22 to 10, // 大雪 -> 子
        0 to 11,  // 小寒 -> 丑
    )

    fun ganzhiMonth(date: LocalDate): String {
        // 最近一个已过的「节」决定月支
        var best: LocalDate? = null
        var bestOffset = 0
        for (yy in date.year - 1..date.year + 1) {
            if (yy !in 2001..2099) continue
            for ((termIdx, offset) in JIE_OFFSETS) {
                val d = LocalDate.of(yy, TERMS[termIdx].month, solarTermDay(yy, termIdx))
                if (!d.isAfter(date) && (best == null || d.isAfter(best))) {
                    best = d
                    bestOffset = offset
                }
            }
        }
        // 干支年以立春为界；寅月干 = ((年干 % 5) * 2 + 2) % 10
        // （甲己之年丙作首、乙庚之岁戊为头、丙辛庚起、丁壬壬起、戊癸甲起）
        val lichun = LocalDate.of(date.year, 2, solarTermDay(date.year, 2))
        val gzYear = if (date.isBefore(lichun)) date.year - 1 else date.year
        val yearStem = Math.floorMod(gzYear - 4, 10)
        val yinStem = ((yearStem % 5) * 2 + 2) % 10
        val stem = (yinStem + bestOffset) % 10
        val branch = (2 + bestOffset) % 12 // 寅=2
        return "${STEMS[stem]}${BRANCHES[branch]}"
    }
}
