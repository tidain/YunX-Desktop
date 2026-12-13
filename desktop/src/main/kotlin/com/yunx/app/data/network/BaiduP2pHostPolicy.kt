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

package com.yunx.app.data.network

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

/**
 * 百度 P2P 的目标地址白名单。
 *
 * 背景：Seed 下发的 `host:port` 由百度节点列表决定，客户端直接建 TCP 连接并 POST
 * `fgid / uid / devuid`。如果不过滤，被劫持或恶意的 Seed 响应就能让客户端
 * 向内网 / 环回 / 云元数据地址发 POST（SSRF、端口探测），并把账号标识送给第三方。
 *
 * 因此这里做两层限制：
 * - 数据面（POP 节点）：只允许**公网单播地址**，拒绝环回、私网、链路本地、CGNAT、
 *   组播、保留段与 IPv4 映射的同类地址；
 * - 控制面（Seed / 上传开关）：只允许百度域名；https 是默认要求，
 *   **唯一例外是 Seed 主机**（它的 443 端口没有监听，只能走 http，见 [PLAINTEXT_CONTROL_HOSTS]）。
 *
 * 纯计算、不碰网络，便于单测覆盖（见 BaiduP2pHostPolicyTest）。
 */
object BaiduP2pHostPolicy {

    /** 控制面允许的域名后缀（百度自家域名）。 */
    private val CONTROL_HOST_SUFFIXES = listOf(".baidu.com", ".baiducontent.com")

    /**
     * 允许走**明文 http** 的控制面主机（白名单，只有 Seed）。
     *
     * `nj.t.bcsp2p.baidu.com:443` 实测没有 TLS 监听（TCP 直接超时），而 Seed 只能走 http；
     * 请求体本身是 AES 加密包，链路上只暴露 `uk` 参数。其它任何主机（包括同域的
     * `pan.baidu.com`）仍然必须 https。
     */
    private val PLAINTEXT_CONTROL_HOSTS = setOf("nj.t.bcsp2p.baidu.com")

    /** Seed 下发的节点地址形态：只接受 IPv4 / IPv6 字面量，不接受主机名。 */
    fun isAllowedPeerHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 45) return false
        if (host.trim() != host) return false
        return host.all { ch ->
            ch.isDigit() || ch in 'a'..'f' || ch in 'A'..'F' || ch == '.' || ch == ':'
        } && (host.contains('.') || host.contains(':'))
    }

    /** 目标地址是否允许建连（只允许公网单播）。 */
    fun isAllowedPeerAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress ||
            address.isLinkLocalAddress || address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        return when {
            address is Inet4Address -> isPublicIpv4(address.address)
            address is Inet6Address -> {
                val raw = address.address
                // IPv4-mapped（::ffff:a.b.c.d）：按 IPv4 规则判断，别让 127.0.0.1 从 IPv6 侧溜进来
                if (isIpv4Mapped(raw)) isPublicIpv4(raw.copyOfRange(12, 16)) else isPublicIpv6(raw)
            }
            else -> false
        }
    }

    /** 解析结果里过滤掉不可用地址；全部不合法时返回空表（调用方据此拒绝建连）。 */
    fun filterAllowed(addresses: List<InetAddress>): List<InetAddress> =
        addresses.filter { isAllowedPeerAddress(it) }

    /**
     * 控制面（Seed / 上传开关）端点校验。
     *
     * - https：只允许百度域名，避免把控制面重定向到第三方主机；
     * - http：只允许 [PLAINTEXT_CONTROL_HOSTS] 里的 Seed 主机（它没有 TLS 端口），
     *   其它百度接口走明文一律拒绝。
     */
    fun isAllowedControlEndpoint(url: String): Boolean {
        val lower = url.lowercase()
        val scheme = when {
            lower.startsWith("https://") -> "https"
            lower.startsWith("http://") -> "http"
            else -> return false
        }
        val authority = lower.removePrefix("$scheme://").substringBefore('/')
        if (authority.isEmpty()) return false
        // 去掉端口与 userinfo，只比较主机名
        val hostAndPort = authority.substringAfterLast('@')
        val host = when {
            hostAndPort.startsWith("[") -> hostAndPort.substringAfter('[').substringBefore(']')
            else -> hostAndPort.substringBefore(':')
        }.substringBefore('?')
        if (host.isEmpty()) return false
        if (scheme == "http") return host in PLAINTEXT_CONTROL_HOSTS
        return host == "baidu.com" || CONTROL_HOST_SUFFIXES.any { host.endsWith(it) }
    }

    // ---------- IPv4 ----------

    private fun isPublicIpv4(raw: ByteArray): Boolean {
        if (raw.size != 4) return false
        val a = raw[0].toInt() and 0xFF
        val b = raw[1].toInt() and 0xFF
        val c = raw[2].toInt() and 0xFF
        return when {
            // 0.0.0.0/8「本网络」
            a == 0 -> false
            // 10.0.0.0/8
            a == 10 -> false
            // 100.64.0.0/10 运营商级 NAT
            a == 100 && b in 64..127 -> false
            // 127.0.0.0/8 环回
            a == 127 -> false
            // 169.254.0.0/16 链路本地（含 169.254.169.254 云元数据）
            a == 169 && b == 254 -> false
            // 172.16.0.0/12
            a == 172 && b in 16..31 -> false
            // 192.0.0.0/24 IETF 协议分配
            a == 192 && b == 0 && c == 0 -> false
            // 192.0.2.0/24 TEST-NET-1
            a == 192 && b == 0 && c == 2 -> false
            // 192.168.0.0/16
            a == 192 && b == 168 -> false
            // 198.18.0.0/15 基准测试
            a == 198 && b in 18..19 -> false
            // 198.51.100.0/24 TEST-NET-2
            a == 198 && b == 51 && c == 100 -> false
            // 203.0.113.0/24 TEST-NET-3
            a == 203 && b == 0 && c == 113 -> false
            // 224.0.0.0/4 组播
            a in 224..239 -> false
            // 240.0.0.0/4 保留（含 255.255.255.255 广播）
            a in 240..255 -> false
            else -> true
        }
    }

    private fun isIpv4Mapped(raw: ByteArray): Boolean {
        if (raw.size != 16) return false
        for (i in 0 until 10) if (raw[i].toInt() != 0) return false
        return (raw[10].toInt() and 0xFF) == 0xFF && (raw[11].toInt() and 0xFF) == 0xFF
    }

    // ---------- IPv6 ----------

    private fun isPublicIpv6(raw: ByteArray): Boolean {
        if (raw.size != 16) return false
        val first = raw[0].toInt() and 0xFF
        val second = raw[1].toInt() and 0xFF
        // ::  未指定地址
        if (raw.all { it.toInt() == 0 }) return false
        // ::1 环回
        if (raw.dropLast(1).all { it.toInt() == 0 } && raw[15].toInt() == 1) return false
        // fe80::/10 链路本地
        if (first == 0xFE && (second and 0xC0) == 0x80) return false
        // fec0::/10 站点本地（已废弃，仍可能被用来指向内网）
        if (first == 0xFE && (second and 0xC0) == 0xC0) return false
        // fc00::/7 唯一本地地址（IPv6 私网）
        if ((first and 0xFE) == 0xFC) return false
        // ff00::/8 组播
        if (first == 0xFF) return false
        // 2001:db8::/32 文档地址
        if (first == 0x20 && second == 0x01 &&
            (raw[2].toInt() and 0xFF) == 0x0D && (raw[3].toInt() and 0xFF) == 0xB8
        ) {
            return false
        }
        // 2002::/16 6to4 与 2001:0::/32 Teredo 会内嵌 IPv4，可能绕过上面的私网判断
        if (first == 0x20 && second == 0x02) return false
        if (first == 0x20 && second == 0x01 &&
            (raw[2].toInt() and 0xFF) == 0 && (raw[3].toInt() and 0xFF) == 0
        ) {
            return false
        }
        return true
    }
}
