package com.yunx.app.data.network

import java.net.InetAddress
import java.net.Inet6Address
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2P 目标地址白名单（维护者评审里的 SSRF 必改项）。
 *
 * 覆盖：数据面只允许公网单播、控制面只允许 https + 百度域名、节点地址只接受 IP 字面量。
 */
class BaiduP2pHostPolicyTest {

    private fun addr(ip: String): InetAddress = InetAddress.getByName(ip)

    @Test
    fun rejectsLoopbackPrivateAndReservedIpv4() {
        val blocked = listOf(
            "127.0.0.1",      // 环回
            "127.1.2.3",      // 环回整段
            "0.0.0.0",        // 本网络
            "10.1.2.3",       // 私网 10/8
            "172.16.0.1",     // 私网 172.16/12 起点
            "172.31.255.254", // 私网 172.16/12 终点
            "192.168.1.1",    // 私网 192.168/16
            "169.254.169.254", // 链路本地（云元数据）
            "100.64.0.1",     // CGNAT 100.64/10 起点
            "100.127.255.255", // CGNAT 终点
            "192.0.2.10",     // TEST-NET-1
            "198.18.0.1",     // 基准测试
            "198.51.100.1",   // TEST-NET-2
            "203.0.113.1",    // TEST-NET-3
            "224.0.0.1",      // 组播
            "255.255.255.255" // 广播
        )
        blocked.forEach { ip ->
            assertFalse("$ip 不应允许建连", BaiduP2pHostPolicy.isAllowedPeerAddress(addr(ip)))
        }
    }

    @Test
    fun allowsPublicUnicastIpv4() {
        val allowed = listOf(
            "1.1.1.1",
            "8.8.8.8",
            "119.75.216.20",
            "172.15.0.1",   // 172.16/12 之外
            "172.32.0.1",   // 172.16/12 之外
            "192.169.0.1",  // 192.168/16 之外
            "100.63.255.255", // CGNAT 之外
            "100.128.0.1"   // CGNAT 之外
        )
        allowed.forEach { ip ->
            assertTrue("$ip 应当允许建连", BaiduP2pHostPolicy.isAllowedPeerAddress(addr(ip)))
        }
    }

    @Test
    fun rejectsLocalAndSpecialIpv6() {
        val blocked = listOf(
            "::1",                  // 环回
            "::",                   // 未指定
            "fe80::1",              // 链路本地
            "fc00::1",              // ULA
            "fd12:3456:789a::1",    // ULA
            "ff02::1",              // 组播
            "2002:7f00:1::1",       // 6to4 内嵌 127.0.0.1
            "2001:db8::1"           // 文档地址
        )
        blocked.forEach { ip ->
            assertFalse("$ip 不应允许建连", BaiduP2pHostPolicy.isAllowedPeerAddress(addr(ip)))
        }
        // IPv4 映射地址按 IPv4 规则判断
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerAddress(addr("::ffff:127.0.0.1")))
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerAddress(addr("::ffff:10.0.0.1")))
        // 直接构造 16 字节的 IPv4-mapped 地址（getByName 通常会把上面的写法归一化成 Inet4Address）
        val mappedPrivate = Inet6Address.getByAddress(
            null,
            ByteArray(16).also { raw ->
                raw[10] = 0xFF.toByte()
                raw[11] = 0xFF.toByte()
                raw[12] = 10
                raw[13] = 0
                raw[14] = 0
                raw[15] = 1
            },
            0
        )
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerAddress(mappedPrivate))
    }

    @Test
    fun allowsPublicIpv6() {
        assertTrue(BaiduP2pHostPolicy.isAllowedPeerAddress(addr("2606:4700:4700::1111")))
    }

    @Test
    fun filterAllowedKeepsOnlyPublicAddresses() {
        val mixed = listOf(addr("10.0.0.1"), addr("8.8.8.8"), addr("127.0.0.1"), addr("169.254.1.1"))
        assertEquals(listOf(addr("8.8.8.8")), BaiduP2pHostPolicy.filterAllowed(mixed))
        assertTrue(BaiduP2pHostPolicy.filterAllowed(emptyList()).isEmpty())
    }

    @Test
    fun peerHostAcceptsOnlyIpLiterals() {
        assertTrue(BaiduP2pHostPolicy.isAllowedPeerHost("1.2.3.4"))
        assertTrue(BaiduP2pHostPolicy.isAllowedPeerHost("2606:4700::1"))
        // 主机名：会绕过「公网 IP」判断的目标解析，直接拒绝
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost("evil.example.com"))
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost("localhost"))
        // 注入类输入
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost("1.2.3.4/pop/tpdata"))
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost("1.2.3.4\r\nHost: evil"))
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost(" 1.2.3.4"))
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost(""))
        assertFalse(BaiduP2pHostPolicy.isAllowedPeerHost("1.2.3.4".repeat(10)))
    }

    @Test
    fun controlEndpointAllowsHttpsBaiduHostsPlusSeedHttp() {
        assertTrue(BaiduP2pHostPolicy.isAllowedControlEndpoint("https://nj.t.bcsp2p.baidu.com/seed"))
        assertTrue(BaiduP2pHostPolicy.isAllowedControlEndpoint("https://pan.baidu.com/cms/config?x=1"))
        assertTrue(BaiduP2pHostPolicy.isAllowedControlEndpoint("https://pan.baidu.com:443/cms/config"))
        // Seed 主机 443 没有监听（实测 TCP 超时），只有它允许 http；其它接口照旧必须 https
        assertTrue(BaiduP2pHostPolicy.isAllowedControlEndpoint("http://nj.t.bcsp2p.baidu.com/seed"))
        assertFalse(BaiduP2pHostPolicy.isAllowedControlEndpoint("http://pan.baidu.com/cms/config"))
        // 第三方域名 / 伪装域名 / userinfo 混淆
        assertFalse(BaiduP2pHostPolicy.isAllowedControlEndpoint("http://evil.example.com/seed"))
        assertFalse(BaiduP2pHostPolicy.isAllowedControlEndpoint("https://evil.example.com/seed"))
        assertFalse(BaiduP2pHostPolicy.isAllowedControlEndpoint("https://baidu.com.evil.example/seed"))
        assertFalse(BaiduP2pHostPolicy.isAllowedControlEndpoint("https://pan.baidu.com@evil.example/seed"))
        assertFalse(BaiduP2pHostPolicy.isAllowedControlEndpoint("ftp://pan.baidu.com/seed"))
    }

    @Test
    fun shippedSeedEndpointKeepsReachableScheme() {
        // 该主机只监听 80：改成 https 会让 P2P 每次初始化失败并静默回退 CDN（下载变慢）
        assertTrue(BaiduConstants.P2P_SEED_URL.startsWith("http://"))
        assertTrue(BaiduP2pHostPolicy.isAllowedControlEndpoint(BaiduConstants.P2P_SEED_URL))
    }
}
