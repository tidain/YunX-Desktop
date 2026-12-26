package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 蓝奏分享页 JS 参数提取的纯逻辑单测（上游 #343）。
 *
 * 新版页面会先声明空占位再赋真值、且变量名随机（`isngis` / `vidksek` 等），
 * 这里锁定「取最后一个非空赋值」「变量名必须完整匹配」两条规则。
 */
class LanzouJsVarTest {

    private val api = LanzouApi()

    @Test
    fun `重复声明时取最后一个非空值`() {
        val html = """
            function down_p(){
                var isngis = '';
                var isngis = 'A2UFOwEwADFVXAY5BTVW';
                data : { 'action':'downprocess','sign':isngis,'kd':kdns,'p':pwd, }
            }
        """.trimIndent()
        assertEquals("A2UFOwEwADFVXAY5BTVW", api.jsVar(html, "isngis"))
    }

    @Test
    fun `随机变量名同样可取值`() {
        val html = "var vidksek = 'AGZbZQ08VWQGDwM8';"
        assertEquals("AGZbZQ08VWQGDwM8", api.jsVar(html, "vidksek"))
    }

    @Test
    fun `postsign 不会被当作 sign`() {
        val html = """
            var postsign = 'c';
            var posign = '?';
        """.trimIndent()
        assertNull(api.jsVar(html, "sign"))
        assertEquals("c", api.jsVar(html, "postsign"))
    }

    @Test
    fun `只有空占位时返回 null`() {
        val html = "var isngis = '';"
        assertNull(api.jsVar(html, "isngis"))
    }

    @Test
    fun `旧的 wp_sign 写法保持可用`() {
        val html = "var wp_sign = 'abc123';"
        assertEquals("abc123", api.jsVar(html, "wp_sign"))
    }
}
