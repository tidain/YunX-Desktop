package com.yunx.app.util

import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 网盘时间字段解析 / 展示（对齐上游 Android 版 ShareDetailScreen 的实现）。
 *
 * 断言尽量不依赖运行机器的时区：时间戳类输入按 epoch 比较，
 * 本地时间类输入用「同格式 round-trip」或先按本地时区构造时间戳再反解。
 */
class FileTimeFormatTest {

    private fun localSeconds(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): String {
        val cal = Calendar.getInstance().apply {
            clear()
            set(year, month, day, hour, minute, second)
        }
        return (cal.timeInMillis / 1000L).toString()
    }

    @Test
    fun parsesSecondAndMillisecondTimestamps() {
        // 百度 server_mtime / server_ctime：10 位秒级
        assertEquals(1_752_513_600_000L, FileTimeFormat.toMillis("1752513600"))
        // 夸克 / UC：13 位毫秒
        assertEquals(1_752_513_600_000L, FileTimeFormat.toMillis("1752513600000"))
    }

    @Test
    fun parsesCompactAndTextFormats() {
        // 139 的可能形态：yyyyMMddHHmmss（按本地时区解释）
        assertEquals(
            "2024-08-01 12:00:00",
            FileTimeFormat.full("20240801120000")
        )
        // 123 / 迅雷文本形态
        assertEquals("2024-08-01 12:00:00", FileTimeFormat.full("2024-08-01 12:00:00"))
        assertEquals("2024-08-01 12:00:00", FileTimeFormat.full("2024/08/01 12:00:00"))
    }

    @Test
    fun parsesIsoWithZoneSuffix() {
        // 带 Z 的时间按 UTC 解释，与世界时区无关
        assertEquals(1_722_513_600_000L, FileTimeFormat.toMillis("2024-08-01T12:00:00Z"))
        // 带 +08:00 偏移
        assertEquals(1_722_484_800_000L, FileTimeFormat.toMillis("2024-08-01T12:00:00+08:00"))
        // 带毫秒小数
        assertEquals(1_722_513_600_000L, FileTimeFormat.toMillis("2024-08-01T12:00:00.000Z"))
    }

    @Test
    fun rejectsUnknownOrEmptyValues() {
        assertNull(FileTimeFormat.toMillis(null))
        assertNull(FileTimeFormat.toMillis(""))
        assertNull(FileTimeFormat.toMillis("   "))
        assertNull(FileTimeFormat.toMillis("not-a-time"))
        assertNull(FileTimeFormat.toMillis("2024-13-45 99:99:99"))
        // 0 会被当成非法（避免显示 1970）
        assertEquals("", FileTimeFormat.short("0"))
        assertEquals("", FileTimeFormat.full("0"))
    }

    @Test
    fun shortFormatUsesYearRelativePattern() {
        val thisYear = Calendar.getInstance().get(Calendar.YEAR)
        assertEquals(
            "01-02 10:30",
            FileTimeFormat.short(localSeconds(thisYear, Calendar.JANUARY, 2, 10, 30, 0))
        )
        // 跨年显示完整日期
        assertEquals("2001-05-06", FileTimeFormat.short(localSeconds(2001, Calendar.MAY, 6, 12, 0, 0)))
        // 无法解析时不占位
        assertEquals("", FileTimeFormat.short(""))
        assertEquals("", FileTimeFormat.short("bogus"))
    }

    @Test
    fun fullFormatKeepsTimeOfDay() {
        val raw = localSeconds(2001, Calendar.MAY, 6, 12, 0, 0)
        assertEquals("2001-05-06 12:00:00", FileTimeFormat.full(raw))
        assertTrue(FileTimeFormat.full(raw).length == 19)
    }
}
