package com.yunx.app.data.network

import com.yunx.app.data.network.model.ShareFile
import com.yunx.app.util.FileTimeFormat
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 阿里云盘分享解析 API（[AlipanApi]）单元测试：覆盖匿名概要、提取码换令牌、
 * 多页游标翻页、去重防循环、下载取链及各类错误码/异常响应场景。
 */
class AlipanApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: AlipanApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = AlipanApi(clientProvider = { redirectToMock(server) })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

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

    private fun jsonResponse(body: JSONObject, code: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json;charset=UTF-8")
            .setBody(body.toString())

    private fun listPage(items: List<JSONObject>, nextMarker: String = ""): MockResponse =
        jsonResponse(
            JSONObject()
                .put("items", JSONArray().apply { items.forEach { put(it) } })
                .put("next_marker", nextMarker)
        )

    private fun fileJson(
        fileId: String,
        name: String,
        type: String = "file",
        size: Long = 2048L,
        parentFileId: String = "root",
        createdAt: String = "2026-05-01T10:00:00.000Z",
        updatedAt: String = "2026-05-02T12:30:45.000Z"
    ): JSONObject = JSONObject()
        .put("file_id", fileId)
        .put("name", name)
        .put("type", type)
        .put("size", size)
        .put("parent_file_id", parentFileId)
        .put("domain_id", "bj29")
        .put("created_at", createdAt)
        .put("updated_at", updatedAt)

    @Test
    fun getShareByAnonymousParsesMetadataAndHeaders() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("share_title", "学习资料合集")
                    .put("share_name", "资料")
                    .put("display_name", "用户A")
                    .put("has_pwd", true)
                    .put("file_count", 3)
                    .put("expiration", "2027-01-01T00:00:00Z")
                    .put("updated_at", "2026-06-01T08:00:00Z")
                    .put(
                        "file_infos",
                        JSONArray().put(
                            JSONObject()
                                .put("file_id", "f1")
                                .put("file_name", "README.pdf")
                                .put("type", "file")
                        )
                    )
            )
        )

        val info = api.getShareByAnonymous("ShareABC123")

        assertEquals("ShareABC123", info.shareId)
        assertEquals("学习资料合集", info.resolvedTitle)
        assertTrue(info.hasPwd)
        assertEquals(3, info.fileCount)
        assertEquals(1, info.fileInfos.size)
        assertEquals("README.pdf", info.fileInfos[0].fileName)
        assertFalse(info.fileInfos[0].isDir)

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/adrive/v3/share_link/get_share_by_anonymous", req.requestUrl?.encodedPath)
        assertEquals("ShareABC123", req.requestUrl?.queryParameter("share_id"))
        assertEquals(AlipanConstants.ORIGIN, req.getHeader("Origin"))
        assertEquals(AlipanConstants.REFERER, req.getHeader("Referer"))
        assertEquals(AlipanConstants.X_CANARY, req.getHeader("x-canary"))
        val reqBody = JSONObject(req.body.readUtf8())
        assertEquals("ShareABC123", reqBody.getString("share_id"))
    }

    @Test
    fun resolvedTitleFallsBackAndIgnoresJsonNull() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("share_title", JSONObject.NULL)
                    .put("share_name", "")
                    .put("display_name", JSONObject.NULL)
                    .put("has_pwd", false)
                    .put(
                        "file_infos",
                        JSONArray().put(
                            JSONObject()
                                .put("file_id", "dir1")
                                .put("file_name", "设计稿目录")
                                .put("type", "folder")
                        )
                    )
            )
        )

        val info = api.getShareByAnonymous("sidNull")

        assertEquals("", info.shareTitle)
        assertEquals("设计稿目录", info.resolvedTitle)
        assertTrue(info.fileInfos[0].isDir)
    }

    @Test
    fun blankShareIdRejectedWithoutNetworkCall() = runBlocking {
        val err = runCatching { api.getShareByAnonymous("   ") }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun getShareTokenSendsTrimmedPwdAndParsesToken() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("share_token", "tok-xyz-999")
                    .put("expire_time", "2026-12-26T15:00:00Z")
                    .put("expires_in", 7200)
            )
        )

        val token = api.getShareToken("ShareABC123", "  a1B2 ")

        assertEquals("tok-xyz-999", token.shareToken)
        assertEquals(7200L, token.expiresIn)
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/v2/share_link/get_share_token", req.requestUrl?.encodedPath)
        val body = JSONObject(req.body.readUtf8())
        assertEquals("ShareABC123", body.getString("share_id"))
        assertEquals("a1B2", body.getString("share_pwd"))
    }

    @Test
    fun getShareTokenEmptyValueThrowsApiException() = runBlocking {
        server.enqueue(jsonResponse(JSONObject().put("share_token", "")))

        val err = runCatching { api.getShareToken("ShareABC123", "") }.exceptionOrNull()

        assertTrue(err is AlipanApiException)
        assertEquals("EmptyShareToken", (err as AlipanApiException).code)
    }

    @Test
    fun listShareFilesExtractsAllFieldsAndTimestamps() = runBlocking {
        server.enqueue(
            listPage(
                listOf(
                    fileJson("dir1", "文档", type = "folder", size = 999L),
                    fileJson("f1", "报告.pdf", type = "file", size = 1048576L)
                )
            )
        )

        val files = api.listAllShareFiles("ShareABC123", "tok-1", "root")

        assertEquals(2, files.size)
        val folder = files[0]
        assertEquals("dir1", folder.fid)
        assertEquals("文档", folder.fname)
        assertTrue(folder.isdir)
        assertEquals(0L, folder.fsize)

        val doc = files[1]
        assertEquals("f1", doc.fid)
        assertEquals("报告.pdf", doc.fname)
        assertFalse(doc.isdir)
        assertEquals(1048576L, doc.fsize)
        assertEquals("root", doc.pdirFid)
        assertEquals("bj29", doc.fidToken)
        assertNotNull(FileTimeFormat.toMillis(doc.modifyTime))
        assertNotNull(FileTimeFormat.toMillis(doc.createTime))

        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/adrive/v2/file/list_by_share", req.requestUrl?.encodedPath)
        assertEquals("tok-1", req.getHeader("x-share-token"))
    }

    @Test
    fun listAllShareFilesPaginatesDeduplicatesAndFiltersSelfRef() = runBlocking {
        server.enqueue(
            listPage(
                listOf(
                    fileJson("dirA", "自身目录", type = "folder", parentFileId = "dirA"),
                    fileJson("f1", "a.txt", parentFileId = "dirA"),
                    fileJson("", "no-id-1.txt", parentFileId = "dirA")
                ),
                nextMarker = "cursor-2"
            )
        )
        server.enqueue(
            listPage(
                listOf(
                    fileJson("f1", "a.txt", parentFileId = "dirA"),
                    fileJson("f2", "b.txt", parentFileId = "dirA"),
                    fileJson("", "no-id-2.txt", parentFileId = "dirA")
                ),
                nextMarker = ""
            )
        )

        val files = api.listAllShareFiles("ShareABC123", "tok-1", "dirA")

        assertEquals(listOf("f1", "", "f2", ""), files.map { it.fid })
        assertEquals(listOf("a.txt", "no-id-1.txt", "b.txt", "no-id-2.txt"), files.map { it.fname })
        assertEquals(2, server.requestCount)

        val firstBody = JSONObject(server.takeRequest().body.readUtf8())
        assertFalse(firstBody.has("marker"))
        val secondBody = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("cursor-2", secondBody.getString("marker"))
    }

    @Test
    fun listAllShareFilesStopsOnStuckMarker() = runBlocking {
        server.enqueue(listPage(listOf(fileJson("f1", "1.txt")), nextMarker = "same"))
        server.enqueue(listPage(listOf(fileJson("f2", "2.txt")), nextMarker = "same"))

        val files = api.listAllShareFiles("ShareABC123", "tok-1", "root")

        assertEquals(listOf("f1", "f2"), files.map { it.fid })
        assertEquals(2, server.requestCount)
    }

    @Test
    fun listAllShareFilesStopsAtMaxPagesCap() = runBlocking {
        val served = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val n = served.incrementAndGet()
                return listPage(listOf(fileJson("f$n", "$n.dat")), nextMarker = "m-$n")
            }
        }

        val files = api.listAllShareFiles("ShareABC123", "tok-1", "root")

        assertEquals(AlipanConstants.MAX_PAGES, files.size)
        assertEquals(AlipanConstants.MAX_PAGES, server.requestCount)
    }

    @Test
    fun mapsKnownShareErrorCodesToFriendlyChineseMessages() = runBlocking {
        val cases = listOf(
            Triple(404, "NotFound.ShareLink", "阿里云盘分享不存在或已失效"),
            Triple(403, "ShareLink.Cancelled", "该阿里云盘分享已被取消"),
            Triple(403, "ShareLink.Expired", "该阿里云盘分享已过期"),
            Triple(403, "ShareLink.Forbidden", "该阿里云盘分享因违规或权限限制无法访问"),
            Triple(401, "ShareLinkTokenInvalid", "阿里云盘分享凭证已失效，请重新解析"),
            Triple(429, "ParamFlowException", "请求过于频繁，请稍后重试")
        )
        for ((httpCode, errCode, expectedMsg) in cases) {
            server.enqueue(
                jsonResponse(
                    JSONObject().put("code", errCode).put("message", "raw detail"),
                    code = httpCode
                )
            )
            val err = runCatching { api.getShareByAnonymous("sid") }.exceptionOrNull()
            assertTrue("expected AlipanApiException for $errCode", err is AlipanApiException)
            assertEquals(expectedMsg, err?.message)
            assertEquals(errCode, (err as AlipanApiException).code)
        }
    }

    @Test
    fun invalidPwdDistinguishesMissingVsWrongPassword() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject().put("code", "InvalidParameter.SharePwd").put("message", "invalid share_pwd"),
                code = 400
            )
        )
        val missingErr = runCatching { api.getShareToken("sid", "") }.exceptionOrNull()
        assertEquals("此阿里云盘分享需要提取码，请输入提取码后重试", missingErr?.message)

        server.enqueue(
            jsonResponse(
                JSONObject().put("code", "InvalidParameter.SharePwd").put("message", "invalid share_pwd"),
                code = 400
            )
        )
        val wrongErr = runCatching { api.getShareToken("sid", "9999") }.exceptionOrNull()
        assertEquals("提取码错误，请核对后重试", wrongErr?.message)
    }

    @Test
    fun handlesNonJsonHttpErrorAndMalformedSuccessBody() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>"))
        val httpErr = runCatching { api.getShareByAnonymous("sid") }.exceptionOrNull()
        assertTrue(httpErr is AlipanApiException)
        assertEquals("HTTP_502", (httpErr as AlipanApiException).code)
        assertTrue(httpErr.message!!.contains("502"))

        server.enqueue(MockResponse().setResponseCode(200).setBody("not-json"))
        val parseErr = runCatching { api.getShareByAnonymous("sid") }.exceptionOrNull()
        assertTrue(parseErr is AlipanApiException)
        assertEquals("InvalidResponse", (parseErr as AlipanApiException).code)
    }

    @Test
    fun getShareDownloadLinkSendsAuthAndParsesUrl() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("download_url", "https://cdn.alipan.com/download/test.zip?sig=abc")
                    .put("size", 4096)
            )
        )
        val file = ShareFile("f1", "test.zip", 100L, false, "root", "")
        val link = api.getShareDownloadLink("sid", "stoken-1", file, "Bearer my-token")

        assertEquals("https://cdn.alipan.com/download/test.zip?sig=abc", link.downloadUrl)
        assertEquals("test.zip", link.filename)
        assertEquals(4096L, link.size)
        val req = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("Bearer my-token", req.getHeader("Authorization"))
        assertEquals("stoken-1", req.getHeader("x-share-token"))
    }

    @Test
    fun getShareDownloadLinkRejectsBlankAuthAndEmptyUrl() = runBlocking {
        val file = ShareFile("f1", "test.zip", 100L, false, "root", "")
        val blankErr = runCatching { api.getShareDownloadLink("sid", "stoken-1", file, "  ") }.exceptionOrNull()
        assertTrue(blankErr is AlipanApiException)
        assertEquals("AccessTokenInvalid", (blankErr as AlipanApiException).code)
        assertEquals(0, server.requestCount)

        server.enqueue(jsonResponse(JSONObject().put("download_url", "")))
        val emptyUrlErr = runCatching { api.getShareDownloadLink("sid", "stoken-1", file, "tok") }.exceptionOrNull()
        assertTrue(emptyUrlErr is AlipanApiException)
        assertEquals("EmptyDownloadUrl", (emptyUrlErr as AlipanApiException).code)
    }

    @Test
    fun refreshTokenUserInfoAndQuotaParseFieldsAndFallback() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("access_token", "at-fresh")
                    .put("refresh_token", "rt-fresh")
                    .put("user_id", "uid-1")
                    .put("nick_name", "云盘用户")
                    .put("default_drive_id", "drv-default")
                    .put("resource_drive_id", "drv-res")
                    .put("expires_in", 7200)
            )
        )
        val tok = api.refreshToken("rt-old")
        assertEquals("at-fresh", tok.accessToken)
        assertEquals("rt-fresh", tok.refreshToken)
        assertEquals("drv-res", tok.resourceDriveId)

        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("user_id", "uid-1")
                    .put("nick_name", "云盘用户")
                    .put("default_drive_id", "drv-default")
                    .put("resource_drive_id", "drv-res")
            )
        )
        val user = api.getUserInfo("at-fresh")
        assertEquals("drv-res", user.preferredDriveId)

        server.enqueue(
            jsonResponse(
                JSONObject().put(
                    "personal_space_info",
                    JSONObject().put("used_size", 1024L * 1024 * 500).put("total_size", 1024L * 1024 * 1024 * 100)
                )
            )
        )
        val quota = api.getQuota("at-fresh", userId = "uid-1")
        assertEquals(1024L * 1024 * 500, quota.used)
        assertEquals(1024L * 1024 * 1024 * 100, quota.total)
    }

    @Test
    fun personalDriveCrudSearchShareAndDownloadWork() = runBlocking {
        // listPersonalFiles
        server.enqueue(listPage(listOf(fileJson("f1", "报告.docx", size = 8192L))))
        val listed = api.listPersonalFiles("at-1", "drv-1", "root", userId = "u1")
        assertEquals(1, listed.size)
        assertEquals("报告.docx", listed[0].fname)

        // searchPersonalFiles
        server.enqueue(listPage(listOf(fileJson("f2", "年度总结.pdf", size = 4096L))))
        val found = api.searchPersonalFiles("at-1", "drv-1", "总结", userId = "u1")
        assertEquals(listOf("年度总结.pdf"), found.map { it.fname })

        // createFolder + renameFile + moveFiles + trashFiles
        server.enqueue(jsonResponse(JSONObject().put("file_id", "dir-new")))
        assertEquals("dir-new", api.createFolder("at-1", "drv-1", "root", "新建目录", userId = "u1"))

        server.enqueue(jsonResponse(JSONObject().put("file_id", "f1").put("name", "新名字.docx")))
        api.renameFile("at-1", "drv-1", "f1", "新名字.docx", userId = "u1")

        server.enqueue(jsonResponse(JSONObject().put("responses", JSONArray().put(JSONObject().put("id", "0").put("status", 200)))))
        api.moveFiles("at-1", "drv-1", listOf("f1"), "dir-new", userId = "u1")

        server.enqueue(jsonResponse(JSONObject().put("responses", JSONArray().put(JSONObject().put("id", "0").put("status", 204)))))
        api.trashFiles("at-1", "drv-1", listOf("f1"), userId = "u1")

        // createShareLink
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("share_id", "ShNew01")
                    .put("share_url", "https://www.alipan.com/s/ShNew01")
                    .put("share_pwd", "a1B2")
                    .put("share_name", "我的分享")
            )
        )
        val share = api.createShareLink(
            accessToken = "at-1",
            driveId = "drv-1",
            fileIds = listOf("f1"),
            title = "我的分享",
            expiredType = com.yunx.app.data.network.model.ShareExpire.SEVEN_DAYS,
            passcode = "a1B2",
            userId = "u1"
        )
        assertEquals("https://www.alipan.com/s/ShNew01", share.shareUrl)
        assertEquals("a1B2", share.passcode)

        // getPersonalDownloadLink
        server.enqueue(jsonResponse(JSONObject().put("url", "https://cdn.alipan.com/personal/f1").put("size", 8192)))
        val dl = api.getPersonalDownloadLink("at-1", "drv-1", listed[0], userId = "u1")
        assertEquals("https://cdn.alipan.com/personal/f1", dl.downloadUrl)
    }

    @Test
    fun deviceSessionSignatureInvalidAutoCreatesSessionAndRetries() = runBlocking {
        // 首次请求返回 DeviceSessionSignatureInvalid
        server.enqueue(
            jsonResponse(
                JSONObject().put("code", "DeviceSessionSignatureInvalid").put("message", "not signed"),
                code = 400
            )
        )
        // 自动调用 create_session 成功
        server.enqueue(jsonResponse(JSONObject().put("result", true)))
        // 重试原请求成功
        server.enqueue(listPage(listOf(fileJson("f9", "恢复成功.txt", size = 128L))))

        val files = api.listPersonalFiles("at-1", "drv-1", "root", userId = "u-retry", refreshToken = "rt-1")
        assertEquals(listOf("恢复成功.txt"), files.map { it.fname })
        assertEquals(3, server.requestCount)
        val r1 = server.takeRequest()
        val r2 = server.takeRequest()
        val r3 = server.takeRequest()
        assertEquals("/adrive/v3/file/list", r1.requestUrl?.encodedPath)
        assertEquals("/users/v1/users/device/create_session", r2.requestUrl?.encodedPath)
        assertEquals("/adrive/v3/file/list", r3.requestUrl?.encodedPath)
        assertNotNull(r3.getHeader("x-signature"))
        assertEquals(130, r3.getHeader("x-signature")?.length)
    }

    @Test
    fun saveShareFilesTransfersAndPropagatesSubItemErrors() = runBlocking {
        server.enqueue(
            jsonResponse(
                JSONObject().put(
                    "responses",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "0")
                            .put("status", 201)
                            .put("body", JSONObject().put("file_id", "saved-f1"))
                    )
                )
            )
        )
        val saved = api.saveShareFiles("at-1", "sid-1", "st-1", listOf("src-f1"), "drv-res", "root", userId = "u1")
        assertEquals(listOf("saved-f1"), saved)

        server.enqueue(
            jsonResponse(
                JSONObject().put(
                    "responses",
                    JSONArray().put(
                        JSONObject()
                            .put("id", "0")
                            .put("status", 400)
                            .put("body", JSONObject().put("code", "QuotaExhausted.Drive").put("message", "no space"))
                    )
                )
            )
        )
        val err = runCatching {
            api.saveShareFiles("at-1", "sid-1", "st-1", listOf("src-f2"), "drv-res", "root", userId = "u1")
        }.exceptionOrNull()
        assertTrue(err is AlipanApiException)
        assertEquals("阿里云盘剩余空间不足", err?.message)
    }

    @Test
    fun getUserInfoFallsBackToDriveMigrateWhenResourceDriveIdMissing() = runBlocking {
        // /v2/user/get 仅返回备份盘 default_drive_id，缺少 resource_drive_id
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("user_id", "uid-mig")
                    .put("nick_name", "资源库用户")
                    .put("default_drive_id", "drv-backup-only")
            )
        )
        // 自动补调 /v2/user/driveMigrate 补齐 resource_drive_id
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("backup_drive_id", "drv-backup-only")
                    .put("resource_drive_id", "drv-resource-real")
            )
        )

        val info = api.getUserInfo("at-valid")
        assertEquals("uid-mig", info.userId)
        assertEquals("drv-backup-only", info.defaultDriveId)
        assertEquals("drv-resource-real", info.resourceDriveId)
        assertEquals("drv-resource-real", info.preferredDriveId)

        val r1 = server.takeRequest()
        val r2 = server.takeRequest()
        assertEquals("/v2/user/get", r1.requestUrl?.encodedPath)
        assertEquals("/v2/user/driveMigrate", r2.requestUrl?.encodedPath)
    }

    @Test
    fun getPersonalDownloadLinkProbesSignedOssRefererOn403Fallback() = runBlocking {
        val signedUrl = server.url("/oss/file.zip?x-oss-additional-headers=referer&x-oss-signature=abc").toString()
        server.enqueue(
            jsonResponse(
                JSONObject()
                    .put("url", signedUrl)
                    .put("size", 3086946L)
            )
        )
        // 第一个候选 Referer (aliyundrive.com/) 模拟 403，第二个候选 (alipan.com/) 返回 206
        server.enqueue(MockResponse().setResponseCode(403).setBody("<Error><Code>SignatureDoesNotMatch</Code></Error>"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("A"))

        val link = api.getPersonalDownloadLink(
            accessToken = "at-valid",
            driveId = "drv-res",
            file = ShareFile("fid-zip", "真题24作业.zip", 3086946L, false, "root", ""),
            userId = "u-1"
        )

        assertEquals(signedUrl, link.downloadUrl)
        assertEquals(AlipanConstants.DOWNLOAD_REFERER_FALLBACK, link.referer)

        server.takeRequest() // get_download_url
        val probe1 = server.takeRequest()
        val probe2 = server.takeRequest()
        assertEquals(AlipanConstants.DOWNLOAD_REFERER_PRIMARY, probe1.getHeader("Referer"))
        assertEquals("bytes=0-0", probe1.getHeader("Range"))
        assertEquals(AlipanConstants.DOWNLOAD_REFERER_FALLBACK, probe2.getHeader("Referer"))
        assertEquals("bytes=0-0", probe2.getHeader("Range"))
    }
}
