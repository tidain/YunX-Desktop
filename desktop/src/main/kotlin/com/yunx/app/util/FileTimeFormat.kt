/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.yunx.app.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 各网盘返回的时间字段格式不统一，这里统一解析成毫秒时间戳再格式化。
 *
 * 与上游 Android 版 `ui/resolve/ShareDetailScreen.kt` 的 `parseModifyTimeMillis` /
 * `formatModifyTime` 保持一致，覆盖：
 * - 百度：`server_mtime` / `server_ctime` —— 10 位秒级时间戳
 * - 夸克 / UC：`updated_at` / `modify_time` —— 13 位毫秒时间戳
 * - 迅雷：`modified_time` —— ISO 8601（带 `Z` 或时区偏移）
 * - 139：`udTime` / `ctTime` 可能是 `yyyyMMddHHmmss` 紧凑串
 * - 123：`UpdateAt` —— ISO 8601 或 `yyyy-MM-dd HH:mm:ss`
 */
object FileTimeFormat {

    /**
     * 把各平台的时间字段解析成毫秒时间戳；无法识别返回 null。
     *
     * 调用方据此隐藏时间，而不是把 0 或空串显示成「1970-01-01」。
     */
    fun toMillis(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null

        // 1) 纯数字：13 位毫秒 / 10 位秒 / 14 位紧凑日期串
        if (text.all { it.isDigit() }) {
            return when (text.length) {
                13 -> text.toLongOrNull()
                10 -> text.toLongOrNull()?.times(1000L)
                14 -> runCatching {
                    SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault()).apply {
                        isLenient = false
                    }.parse(text)?.time
                }.getOrNull()
                // 其余长度按数值大小推断秒/毫秒（阈值≈1973 年的毫秒值）
                else -> text.toLongOrNull()
                    ?.let { if (it > 100_000_000_000L) it else it * 1000L }
            }
        }

        // 2) 文本时间：先剥离时区后缀，再按「长 → 短」模式尝试解析
        var work = text.replace('T', ' ')
        var zone: TimeZone? = null
        if (work.endsWith("Z", ignoreCase = true)) {
            zone = TimeZone.getTimeZone("UTC")
            work = work.dropLast(1)
        } else {
            val offset = Regex("([+-]\\d{2}:?\\d{2})$").find(work)
            if (offset != null) {
                zone = TimeZone.getTimeZone("GMT${offset.groupValues[1]}")
                work = work.removeRange(offset.range)
            }
        }
        // 去掉毫秒小数部分
        val body = work.trim().substringBefore('.')
        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy/MM/dd HH:mm:ss",
            "yyyy-MM-dd",
            "yyyy/MM/dd"
        )
        for (pattern in patterns) {
            val format = SimpleDateFormat(pattern, Locale.getDefault())
            format.isLenient = false
            if (zone != null) format.timeZone = zone
            runCatching { format.parse(body) }.getOrNull()?.let { return it.time }
        }
        return null
    }

    /**
     * 列表副标题用的紧凑格式：今年内 `MM-dd HH:mm`，跨年 `yyyy-MM-dd`。
     * 无法解析返回空串（调用方据此隐藏，不占副标题位置）。
     */
    fun short(raw: String?): String {
        val millis = toMillis(raw)?.takeIf { it > 0L } ?: return ""
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        val pattern = if (cal.get(Calendar.YEAR) == Calendar.getInstance().get(Calendar.YEAR)) {
            "MM-dd HH:mm"
        } else {
            "yyyy-MM-dd"
        }
        return runCatching {
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(millis))
        }.getOrDefault("")
    }

    /** 详情用的完整格式 `yyyy-MM-dd HH:mm:ss`；无法解析返回空串。 */
    fun full(raw: String?): String {
        val millis = toMillis(raw)?.takeIf { it > 0L } ?: return ""
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
        }.getOrDefault("")
    }
}
