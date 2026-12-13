package com.yunx.app.data.network

import com.yunx.app.data.network.model.ShareFile
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 个人网盘目录列表的自动翻页（[XunleiApi.getFiles]）。
 *
 * 回归背景：桌面版此前把 `page_token` 写死为空、单页 `limit=50`，且丢弃响应的
 * `next_page_token`，导致单目录超过 50 项时只显示首屏。这里用 MockWebServer 把
 * `api-pan.xunlei.com` 的请求重写到本地 server，端到端验证「按游标翻完所有页」。
 */
class XunleiApiPagingTest {

    private lateinit var server: MockWebServer
    private lateinit var api: XunleiApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = XunleiApi(clientProvider = { redirectToMock(server) })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** 把生产代码里写死的 api-pan.xunlei.com 重定向到本地 MockWebServer，不改生产代码。 */
    private fun redirectToMock(server: MockWebServer): OkHttpClient {
        val base = server.url("/")
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.newBuilder()
                    .scheme(base.scheme)
                    .host(base.host)
                    .port(base.port)
                    .build()
                chain.proceed(request.newBuilder().url(url).build())
            }
            .build()
    }

    private fun page(fids: List<String>, nextPageToken: String): MockResponse {
        val files = JSONArray()
        for (fid in fids) {
            files.put(
                JSONObject()
                    .put("id", fid)
                    .put("name", "$fid.dat")
                    .put("size", 1024)
                    .put("kind", "drive#file")
                    .put("parent_id", "0")
                    .put("modified_time", "2026-01-01T00:00:00Z")
            )
        }
        val data = JSONObject()
            .put("files", files)
            .put("next_page_token", nextPageToken)
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(JSONObject().put("data", data).toString())
    }

    private fun getFiles(dirFid: String = "0"): List<ShareFile>? =
        runBlocking { api.getFiles(dirFid, "access-token", "device-id", "captcha-token") }

    @Test
    fun aggregatesAllPagesInOrder() {
        server.enqueue(page(listOf("f1", "f2"), "t2"))
        server.enqueue(page(listOf("f3", "f4"), "t3"))
        server.enqueue(page(listOf("f5"), ""))

        val files = getFiles()

        assertEquals(listOf("f1", "f2", "f3", "f4", "f5"), files?.map { it.fid })
        assertEquals(3, server.requestCount)

        val tokens = (1..3).map { server.takeRequest().requestUrl?.queryParameter("page_token") }
        assertEquals(listOf("", "t2", "t3"), tokens)
    }

    @Test
    fun sendsContractParametersOnEveryPage() {
        server.enqueue(page(listOf("f1"), "t2"))
        server.enqueue(page(listOf("f2"), ""))

        getFiles(dirFid = "dir-42")

        // 先断言请求数：少发一页时要立刻失败，而不是卡在 takeRequest()
        assertEquals(2, server.requestCount)
        repeat(2) {
            val request = server.takeRequest(2, TimeUnit.SECONDS) ?: error("请求数不足")
            val url = request.requestUrl
            assertEquals("GET", request.method)
            assertEquals("/drive/v1/files", url?.encodedPath)
            assertEquals("dir-42", url?.queryParameter("parent_id"))
            assertEquals("100", url?.queryParameter("limit"))
            assertEquals("true", url?.queryParameter("with_audit"))
            // 回收站过滤条件必须保留（否则已删除文件会混进列表）
            assertEquals("""{"trashed":{"eq":false}}""", url?.queryParameter("filters"))
            assertEquals("Bearer access-token", request.getHeader("Authorization"))
            assertEquals("captcha-token", request.getHeader("X-Captcha-Token"))
        }
    }

    @Test
    fun filesUrlPointsToXunleiPanHost() {
        // 上面的用例把 host 重写到本地 server，这里单独锁住生产常量，
        // 避免「测试全绿但实际请求打到别的域名」这种盲区
        assertEquals("https://api-pan.xunlei.com/drive/v1/files", XunleiConstants.FILES_URL)
    }

    @Test
    fun emptyDirectoryReturnsNull() {
        server.enqueue(page(emptyList(), ""))

        assertNull(getFiles())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun singlePageReturnsEveryFile() {
        val fids = (1..150).map { "f$it" }
        server.enqueue(page(fids, ""))

        val files = getFiles()

        assertEquals(150, files?.size ?: -1)
        assertEquals(fids, files?.map { it.fid })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun duplicateFidAcrossPagesIsDeduplicated() {
        server.enqueue(page(listOf("f1", "f2"), "t2"))
        // 服务端重复返回上一页的 f2：结果里 f2 只应出现一次
        server.enqueue(page(listOf("f2", "f3"), ""))

        val files = getFiles()

        assertEquals(listOf("f1", "f2", "f3"), files?.map { it.fid })
    }

    @Test
    fun repeatedPageWithAdvancedCursorDoesNotStopEarly() {
        server.enqueue(page(listOf("f1"), "t2"))
        // 第 2 页内容与第 1 页完全重合，但游标仍然前进：说明后面还有页，不能提前收尾
        server.enqueue(page(listOf("f1"), "t3"))
        server.enqueue(page(listOf("f2"), ""))

        val files = getFiles()

        assertEquals(listOf("f1", "f2"), files?.map { it.fid })
        assertEquals(3, server.requestCount)
    }

    @Test
    fun emptyMiddlePageWithCursorContinues() {
        server.enqueue(page(listOf("f1"), "t2"))
        // 空中间页（服务端过滤/扫描中可能返回空页），游标非空就必须继续
        server.enqueue(page(emptyList(), "t3"))
        server.enqueue(page(listOf("f2"), ""))

        val files = getFiles()

        assertEquals(listOf("f1", "f2"), files?.map { it.fid })
        assertEquals(3, server.requestCount)
    }

    @Test
    fun blankFidEntriesAreKept() {
        server.enqueue(page(listOf("", "f1"), "t2"))
        // 缺 id 的异常数据没有可靠去重键：宁可重复展示，也不能合并成一条
        server.enqueue(page(listOf("", "f2"), ""))

        val files = getFiles()

        assertEquals(listOf("", "f1", "", "f2"), files?.map { it.fid })
    }

    @Test
    fun cursorWithSpecialCharactersIsRoundTripped() {
        val cursor = "a+b/c=d&e%f"
        server.enqueue(page(listOf("f1"), cursor))
        server.enqueue(page(listOf("f2"), ""))

        val files = getFiles()

        assertEquals(listOf("f1", "f2"), files?.map { it.fid })
        server.takeRequest(2, TimeUnit.SECONDS)
        val second = server.takeRequest(2, TimeUnit.SECONDS) ?: error("请求数不足")
        assertEquals(cursor, second.requestUrl?.queryParameter("page_token"))
    }

    @Test
    fun pageLimitStopsAtOneHundredPages() {
        val served = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = served.incrementAndGet()
                // 每页都给新条目 + 非空游标，迫使翻页一直继续，验证 100 页封顶
                return page(listOf("f$n"), "next-$n")
            }
        }

        val files = getFiles()

        assertEquals(100, files?.size ?: -1)
        assertEquals(100, server.requestCount)
    }

    @Test
    fun httpErrorPropagates() {
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"internal_error"}"""))

        val failure = runCatching { getFiles() }.exceptionOrNull()

        assertNotNull(failure)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun businessErrorPropagates() {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":"invalid_argument","error_description":"parent_id 不存在"}""")
        )

        val failure = runCatching { getFiles() }.exceptionOrNull()

        assertEquals("parent_id 不存在", failure?.message)
    }
}
