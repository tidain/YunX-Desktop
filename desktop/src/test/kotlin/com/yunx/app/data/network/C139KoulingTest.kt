package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 139 云盘口令的**纯逻辑**单测（不碰网络）：口令识别 + XML 请求构造 + XML 响应解析。
 *
 * 请求/响应样例按真实抓包裁剪字段，口令本体换成合成值，避免把真实分享码写进仓库。
 */
class C139KoulingTest {

    // ---------------- 口令识别 ----------------

    @Test
    fun `从整段分享文案里取出普通口令与提取码`() {
        val text = """
            提取码: 222i
            /*Test123Code:/
            复制本段信息，打开「中国移动云盘APP」获取。人人不限速，移动用户免流量！
        """.trimIndent()
        val parsed = C139KoulingParser.parse(text)
        assertEquals("Test123Code", parsed?.code)
        assertEquals(1, parsed?.codeType)
        assertEquals("222i", parsed?.password)
    }

    @Test
    fun `口令前后的标题与表情不影响识别`() {
        val parsed = C139KoulingParser.parse("🎁【资源】/*abc_-123:/ 复制打开看看")
        assertEquals("abc_-123", parsed?.code)
        assertEquals(1, parsed?.codeType)
        assertEquals("", parsed?.password)
    }

    @Test
    fun `纯中文口令按 codeType 2 处理`() {
        val parsed = C139KoulingParser.parse("/*分享码:/ 提取码：abcd")
        assertEquals("分享码", parsed?.code)
        assertEquals(2, parsed?.codeType)
        assertEquals("abcd", parsed?.password)
    }

    @Test
    fun `普通链接与普通文案都不当口令`() {
        assertNull(C139KoulingParser.parse("https://yun.139.com/shareweb/#/w/i/SampleLink01"))
        assertNull(C139KoulingParser.parse("张三丰资源"))
        // 只有口语里的斜杠星号，没有「:/」收尾：不是口令
        assertNull(C139KoulingParser.parse("/* 注释 */"))
    }

    // ---------------- XML 请求构造 ----------------

    @Test
    fun `带提取码时第一段请求必须同时置 isPasswd 1`() {
        val xml = buildC139KoulingInfoRequest(
            C139Kouling(code = "Test123Code", codeType = 1, password = "222i"),
            account = "13800000000",
            password = "222i"
        )
        assertTrue(xml.contains("<isPasswd>1</isPasswd>"))
        assertTrue(xml.contains("<passwd><![CDATA[222i]]></passwd>"))
        assertTrue(xml.contains("<linkCode><![CDATA[Test123Code]]></linkCode>"))
        assertTrue(xml.contains("<linkCodeType>1</linkCodeType>"))
        assertTrue(xml.contains("<account>13800000000</account>"))
    }

    @Test
    fun `没有提取码时 isPasswd 为 0`() {
        val xml = buildC139KoulingInfoRequest(
            C139Kouling(code = "Test123Code", codeType = 1),
            account = "",
            password = ""
        )
        assertTrue(xml.contains("<isPasswd>0</isPasswd>"))
        assertTrue(xml.contains("<passwd><![CDATA[]]></passwd>"))
    }

    @Test
    fun `第二段请求带最终提取码且 linkID 留空`() {
        val xml = buildC139KoulingGeneralRequest(
            C139Kouling(code = "分享码", codeType = 2, password = "abcd"),
            account = "",
            password = "abcd"
        )
        assertTrue(xml.contains("<linkID></linkID>"))
        assertTrue(xml.contains("<passwd><![CDATA[abcd]]></passwd>"))
        assertTrue(xml.contains("<linkCodeType>2</linkCodeType>"))
        assertTrue(xml.contains("<isLinkCode>0</isLinkCode>"))
    }

    @Test
    fun `账号按 XML 文本转义_口令按 CDATA 转义`() {
        val xml = buildC139KoulingGeneralRequest(
            C139Kouling(code = "a]]>b", codeType = 1),
            account = "a&b<c>\"d\"",
            password = "p]]>w"
        )
        assertTrue(xml.contains("<account>a&amp;b&lt;c&gt;&quot;d&quot;</account>"))
        // CDATA 里的 ]]> 必须被拆成 ]]]]><![CDATA[>，否则 XML 提前结束
        assertTrue(xml.contains("<linkCode><![CDATA[a]]]]><![CDATA[>b]]></linkCode>"))
        assertTrue(xml.contains("<passwd><![CDATA[p]]]]><![CDATA[>w]]></passwd>"))
    }

    // ---------------- XML 响应解析 ----------------

    @Test
    fun `解析第一段响应拿到标题与服务端回吐的提取码`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <result resultCode="0" desc="">
               <getOutLinkInfoRes>
                  <pCaID>root</pCaID>
                  <password>222i</password>
                  <lkName>测试分享</lkName>
                  <coLst length="1">
                     <outLinkCoInfo>
                        <coID>fid0000000000000000000000000001</coID>
                        <coName>sample.png</coName>
                     </outLinkCoInfo>
                  </coLst>
               </getOutLinkInfoRes>
            </result>
        """.trimIndent()
        val info = parseC139KoulingInfo(xml)
        assertEquals("测试分享", info.title)
        assertEquals("222i", info.password)
    }

    @Test
    fun `解析第二段响应拿到官方分享链接`() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <result resultCode="0" desc="">
               <getOutLinkGeneralRes>
                  <getOutLinkGeneralResp>
                     <outLinkGeneral length="1">
                        <outLink>
                           <linkID>SampleLink01</linkID>
                           <passwd></passwd>
                           <url>https://yun.139.com/shareweb/#/w/i/SampleLink01</url>
                           <lkName>sample.png</lkName>
                        </outLink>
                     </outLinkGeneral>
                  </getOutLinkGeneralResp>
               </getOutLinkGeneralRes>
            </result>
        """.trimIndent()
        val resolved = parseC139KoulingGeneral(xml)
        assertEquals("https://yun.139.com/shareweb/#/w/i/SampleLink01", resolved.shareUrl)
        assertEquals("SampleLink01", resolved.linkId)
        assertEquals("sample.png", resolved.title)
    }

    @Test
    fun `服务端错误码与描述要带出去`() {
        val xml = """
            <result resultCode="9188" desc="提取码非法">
               <getOutLinkInfoRes/>
            </result>
        """.trimIndent()
        try {
            parseC139KoulingInfo(xml)
            fail("应抛出解析失败")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("提取码非法"))
            assertTrue(e.message.orEmpty().contains("9188"))
        }
    }

    @Test
    fun `响应缺少分享链接时报错而不是返回空链接`() {
        val xml = """<result resultCode="0" desc=""><getOutLinkGeneralRes/></result>"""
        try {
            parseC139KoulingGeneral(xml)
            fail("应抛出解析失败")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("缺少分享链接"))
        }
    }

    @Test
    fun `非 XML 响应按格式异常处理`() {
        try {
            parseC139KoulingInfo("{\"resultCode\":\"0\"}")
            fail("应抛出解析失败")
        } catch (e: IllegalStateException) {
            assertTrue(e.message.orEmpty().contains("格式异常"))
        }
    }
}
