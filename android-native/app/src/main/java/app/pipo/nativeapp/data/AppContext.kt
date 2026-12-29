package app.pipo.nativeapp.data

import android.icu.util.ChineseCalendar
import android.icu.util.Calendar as IcuCalendar
import java.util.Calendar
import java.util.Locale

/**
 * 镜像 src/lib/app-context.ts —— 给 AI 输入的"当下"锚点。
 *
 * 时段 / 周几 / 节日由本机日历推（农历节日用 ICU 农历换算，不联网）；天气由调用方传入。
 * 法定调休每年不同，这里不建表：工作日只按周一到周五 + 固定法定节日推断，喂给 AI 时只当线索。
 */
object AppContext {
    /** describeContext 返回值：单行人话描述给 USER prompt 当 "当下：" 锚点 */
    fun describe(weather: Weather.Snapshot? = null): String {
        val cal = Calendar.getInstance()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val day = dayLabel(dow)
        val period = periodLabel(hour)
        val weekend = if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) "（周末）" else ""
        val daysToWeekend = daysUntilWeekend(dow)
        val anchor = when {
            weekend.isNotEmpty() -> ""
            daysToWeekend == 1 -> " · 明天就周末"
            daysToWeekend == 2 -> " · 还有两天周末"
            else -> ""
        }
        val festival = festivalLine(cal)?.let { " · $it" }.orEmpty()
        val w = if (weather != null) " · ${weather.summary} ${weather.tempC}°" else ""
        return "$day$period$weekend$anchor$festival$w"
    }

    /**
     * 聊天 / 动作回复用的"此刻"：日期时间、上下班节奏、周末与节日、天气。
     * 例："10月26日 周一 08:40 · 工作日早上通勤时段 · 多云 14°"。
     */
    fun moment(weather: Weather.Snapshot? = null, cal: Calendar = Calendar.getInstance()): String {
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val parts = mutableListOf(
            String.format(
                Locale.ROOT,
                "%d月%d日 %s %02d:%02d",
                cal.get(Calendar.MONTH) + 1,
                cal.get(Calendar.DAY_OF_MONTH),
                dayLabel(dow),
                hour,
                cal.get(Calendar.MINUTE),
            ),
        )
        val offDay = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY || isPublicHoliday(cal)
        parts.add(if (offDay) "休息日${restPeriodLabel(hour)}" else "工作日${workRhythmLabel(hour)}")
        if (!offDay) {
            when (daysUntilWeekend(dow)) {
                1 -> parts.add("明天周末")
                2 -> parts.add("后天周末")
            }
        }
        festivalLine(cal)?.let(parts::add)
        if (weather != null) parts.add("${weather.summary} ${weather.tempC}°")
        return parts.joinToString(" · ")
    }

    fun dayLabel(dow: Int): String = when (dow) {
        Calendar.MONDAY -> "周一"
        Calendar.TUESDAY -> "周二"
        Calendar.WEDNESDAY -> "周三"
        Calendar.THURSDAY -> "周四"
        Calendar.FRIDAY -> "周五"
        Calendar.SATURDAY -> "周六"
        else -> "周日"
    }

    fun periodLabel(hour: Int): String = when (hour) {
        in 5..10 -> "上午"
        in 11..13 -> "中午"
        in 14..17 -> "下午"
        in 18..21 -> "傍晚"
        in 22..23, 0 -> "深夜"
        else -> "凌晨"
    }

    private fun workRhythmLabel(hour: Int): String = when (hour) {
        in 5..6 -> "清晨"
        in 7..8 -> "早上通勤时段"
        in 9..11 -> "上午上班时段"
        in 12..13 -> "午休时段"
        in 14..17 -> "下午上班时段"
        in 18..19 -> "下班时段"
        in 20..22 -> "晚上"
        else -> "深夜"
    }

    private fun restPeriodLabel(hour: Int): String = when (hour) {
        in 5..6 -> "清晨"
        in 7..10 -> "上午"
        in 11..13 -> "中午"
        in 14..17 -> "下午"
        in 18..19 -> "傍晚"
        in 20..22 -> "晚上"
        else -> "深夜"
    }

    /** 今天的节日，或 7 天内最近的下一个节日；国庆黄金周内给出第几天。 */
    private fun festivalLine(cal: Calendar): String? {
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val today = festivalOn(cal)?.let { "今天是$it" }
        if (month == 10 && day in 2..7) return listOfNotNull("国庆假期第${day}天", today).joinToString("，")
        if (today != null) return today
        for (ahead in 1..7) {
            val future = (cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, ahead) }
            festivalOn(future)?.let { name ->
                return if (ahead == 1) "明天就是$name" else "再${ahead}天就是$name"
            }
        }
        return null
    }

    private fun festivalOn(cal: Calendar): String? {
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        SOLAR_FESTIVALS[month * 100 + day]?.let { return it }
        if (month == 4 && day == qingmingDay(cal.get(Calendar.YEAR))) return "清明节"
        val lunar = lunarOf(cal) ?: return null
        if (lunar.leap) return null
        LUNAR_FESTIVALS[lunar.month * 100 + lunar.day]?.let { return it }
        val tomorrow = lunarOf((cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) })
        return if (tomorrow != null && !tomorrow.leap && tomorrow.month == 1 && tomorrow.day == 1) "除夕" else null
    }

    /** 固定放假的法定节日（不含调休）。 */
    private fun isPublicHoliday(cal: Calendar): Boolean {
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        if (month == 10 && day in 1..7) return true
        if (month == 1 && day == 1) return true
        if (month == 5 && day == 1) return true
        if (month == 4 && day == qingmingDay(cal.get(Calendar.YEAR))) return true
        val lunar = lunarOf(cal) ?: return false
        if (lunar.leap) return false
        return (lunar.month == 1 && lunar.day in 1..3) || (lunar.month == 5 && lunar.day == 5) ||
            (lunar.month == 8 && lunar.day == 15) || festivalOn(cal) == "除夕"
    }

    private data class LunarDate(val month: Int, val day: Int, val leap: Boolean)

    private fun lunarOf(cal: Calendar): LunarDate? = runCatching {
        // 取当天正午换算，避开时区边界把日期算偏。
        val noon = (cal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 12)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val lunar = ChineseCalendar().apply { timeInMillis = noon.timeInMillis }
        LunarDate(
            month = lunar.get(IcuCalendar.MONTH) + 1,
            day = lunar.get(IcuCalendar.DAY_OF_MONTH),
            leap = lunar.get(IcuCalendar.IS_LEAP_MONTH) == 1,
        )
    }.getOrNull()

    /** 21 世纪清明日期（4 月几号）。 */
    private fun qingmingDay(year: Int): Int {
        val y = year % 100
        return (y * 0.2422 + 4.81).toInt() - y / 4
    }

    private val SOLAR_FESTIVALS = mapOf(
        101 to "元旦",
        214 to "情人节",
        308 to "妇女节",
        501 to "劳动节",
        504 to "青年节",
        520 to "520",
        601 to "儿童节",
        1001 to "国庆节",
        1031 to "万圣节",
        1224 to "平安夜",
        1225 to "圣诞节",
        1231 to "跨年夜",
    )

    private val LUNAR_FESTIVALS = mapOf(
        101 to "春节",
        115 to "元宵节",
        505 to "端午节",
        707 to "七夕",
        815 to "中秋节",
        909 to "重阳节",
        1208 to "腊八",
    )

    private fun daysUntilWeekend(dow: Int): Int = when (dow) {
        Calendar.SATURDAY, Calendar.SUNDAY -> 0
        Calendar.MONDAY -> 5
        Calendar.TUESDAY -> 4
        Calendar.WEDNESDAY -> 3
        Calendar.THURSDAY -> 2
        Calendar.FRIDAY -> 1
        else -> -1
    }

    /**
     * 跨 session 记忆 digest —— 镜像 React getMemoryDigest。
     * 喂给 GREETING_SYSTEM / 主聊天 USER。
     *
     * 包含：陪伴痕迹（总播放数 + 上次说过的话）+ 用户自述事实 + 口味画像摘要。
     * 故意**不**包含 loveArtists / skipHotArtists —— 见 PetMemory 模块顶部注释。
     */
    suspend fun memoryDigest(): String? {
        val profile = PipoGraph.tasteProfileStore.flow.value
        val mem = runCatching { PipoGraph.petMemory }.getOrNull()
        val behaviorTotal = runCatching { PipoGraph.behaviorLog.readAll().size }.getOrDefault(0)

        val parts = mutableListOf<String>()
        if (behaviorTotal > 0) parts.add("听过 $behaviorTotal 首")

        // 上次说过的话
        mem?.lastUtterance()?.let { last ->
            val ageMin = ((System.currentTimeMillis() / 1000 - last.tsSec) / 60).toInt()
            val ageLabel = when {
                ageMin < 5 -> "刚刚"
                ageMin < 60 -> "$ageMin 分钟前"
                ageMin < 24 * 60 -> "${ageMin / 60} 小时前"
                else -> "${ageMin / (60 * 24)} 天前"
            }
            parts.add("上次说\"${last.text.take(30)}\"($ageLabel)")
        }

        val effective = PipoGraph.userTaste.userFacts.value
        if (effective.isNotBlank()) parts.add("自述:${effective.trim().take(120)}")

        // 口味画像摘要
        if (profile != null) {
            if (profile.topArtists.isNotEmpty()) {
                parts.add("常听：" + profile.topArtists.take(5).joinToString("、") { it.name })
            }
            if (profile.genres.isNotEmpty()) {
                parts.add("流派：" + profile.genres.take(4).joinToString("、") { it.tag })
            }
            if (profile.taglines.isNotEmpty()) parts.add(profile.taglines.first())
        }

        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
