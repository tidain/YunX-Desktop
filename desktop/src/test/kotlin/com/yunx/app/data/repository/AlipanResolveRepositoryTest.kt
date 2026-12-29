package com.yunx.app.data.repository

import com.yunx.app.data.network.AlipanApi
import com.yunx.app.data.network.AlipanApiException
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.data.network.model.ShareFile
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 阿里云盘分享解析仓库（[AlipanResolveRepository]）端到端测试：
 * 覆盖公开链接、带提取码链接、缺失/错误提取码、子目录直链、无效链接及转存/下载边界行为。
 */
class AlipanResolveRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var repo: AlipanResolveRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val api = AlipanApi(clientProvider = { redirectToMock(server) })
        repo = AlipanResolveRepository(api)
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

    private fun json(obj: JSONObject, code: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .setHeader("Content-Type", "application/json;charset=UTF-8")
            .setBody(obj.toString())

    @Test
    fun resolvesPublicShareAndListsRootAndSubfolder() = runBlocking {
        server.enqueue(
            json(
                JSONObject()
                    .put("share_title", "前端电子书")
                    .put("has_pwd", false)
                    .put("file_count", 2)
            )
        )
        server.enqueue(json(JSONObject().put("share_token", "st-public").put("expires_in", 7200)))
        server.enqueue(
            json(
                JSONObject().put(
                    "items",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("file_id", "dir-01")
                                .put("name", "第1章")
                                .put("type", "folder")
                                .put("parent_file_id", "root")
                        )
                        .put(
                            JSONObject()
                                .put("file_id", "file-01")
                                .put("name", "目录.txt")
                                .put("type", "file")
                                .put("size", 512)
                                .put("parent_file_id", "root")
                        )
                ).put("next_marker", "")
            )
        )
        server.enqueue(
            json(
                JSONObject().put(
                    "items",
                    JSONArray().put(
                        JSONObject()
                            .put("file_id", "file-02")
                            .put("name", "01-入门.pdf")
                            .put("type", "file")
                            .put("size", 2048000)
                            .put("parent_file_id", "dir-01")
                    )
                ).put("next_marker", "")
            )
        )

        val session = repo.createSession("https://www.alipan.com/s/Abc123Def45", null, "").getOrThrow()
        assertEquals("Abc123Def45", session.shareId)
        assertEquals("st-public", session.stoken)
        assertEquals("前端电子书", session.title)

        val rootFiles = repo.listFiles(session, AlipanConstants.ROOT_PARENT_ID, "").getOrThrow()
        assertEquals(2, rootFiles.size)
        assertTrue(rootFiles[0].isdir)
        assertEquals("第1章", rootFiles[0].fname)
        assertFalse(rootFiles[1].isdir)
        assertEquals(512L, rootFiles[1].fsize)

        val subFiles = repo.listFiles(session, "dir-01", "").getOrThrow()
        assertEquals(1, subFiles.size)
        assertEquals("01-入门.pdf", subFiles[0].fname)
        assertEquals(2048000L, subFiles[0].fsize)
    }

    @Test
    fun resolvesEncryptedShareWithEmbeddedAndExplicitPassword() = runBlocking {
        // 场景 1：文案自带提取码，手动 pwd 为 null
        server.enqueue(json(JSONObject().put("share_title", "加密合集").put("has_pwd", true)))
        server.enqueue(json(JSONObject().put("share_token", "st-enc-1")))

        val s1 = repo.createSession(
            "「加密合集」 https://www.aliyundrive.com/s/EncShare01 提取码：k8M2",
            null,
            ""
        ).getOrThrow()
        assertEquals("st-enc-1", s1.stoken)
        server.takeRequest() // anonymous
        val tokenReq1 = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("k8M2", tokenReq1.getString("share_pwd"))

        // 场景 2：显式传入 pwd 时优先覆盖链接里的提取码
        server.enqueue(json(JSONObject().put("share_title", "加密合集").put("has_pwd", true)))
        server.enqueue(json(JSONObject().put("share_token", "st-enc-2")))

        val s2 = repo.createSession(
            "https://www.alipan.com/s/EncShare01?pwd=old1",
            "new2",
            ""
        ).getOrThrow()
        assertEquals("st-enc-2", s2.stoken)
        server.takeRequest() // anonymous
        val tokenReq2 = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("new2", tokenReq2.getString("share_pwd"))
    }

    @Test
    fun encryptedShareWithoutPasswordFastFailsBeforeTokenCall() = runBlocking {
        server.enqueue(json(JSONObject().put("share_title", "需要密码").put("has_pwd", true)))

        val result = repo.createSession("https://www.alipan.com/s/NeedPwd99", null, "")

        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertTrue(err is AlipanApiException)
        assertEquals("SharePwdRequired", (err as AlipanApiException).code)
        assertEquals("此阿里云盘分享需要提取码，请输入提取码后重试", err.message)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun wrongPasswordPropagatesFriendlyError() = runBlocking {
        server.enqueue(json(JSONObject().put("share_title", "加密文件").put("has_pwd", true)))
        server.enqueue(
            json(
                JSONObject().put("code", "InvalidParameter.SharePwd").put("message", "wrong pwd"),
                code = 400
            )
        )

        val result = repo.createSession("https://www.alipan.com/s/NeedPwd99", "0000", "")

        assertTrue(result.isFailure)
        assertEquals("提取码错误，请核对后重试", result.exceptionOrNull()?.message)
    }

    @Test
    fun deepFolderLinkStartsAtFolderIdAndClearsWhenReopenedAtRoot() = runBlocking {
        server.enqueue(json(JSONObject().put("share_title", "").put("has_pwd", false)))
        server.enqueue(json(JSONObject().put("share_token", "st-folder")))
        server.enqueue(json(JSONObject().put("items", JSONArray()).put("next_marker", "")))
        server.enqueue(json(JSONObject().put("items", JSONArray()).put("next_marker", "")))

        val session = repo.createSession(
            "https://www.alipan.com/s/DeepShare1/folder/folderXYZ999",
            null,
            ""
        ).getOrThrow()
        // 所有标题字段均为空时回退默认标题
        assertEquals("阿里云盘分享", session.title)

        repo.listFiles(session, AlipanConstants.ROOT_PARENT_ID, "").getOrThrow()
        repo.listFiles(session, "subChild888", "").getOrThrow()

        server.takeRequest() // anonymous
        server.takeRequest() // token
        val rootListBody = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("folderXYZ999", rootListBody.getString("parent_file_id"))
        val childListBody = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("subChild888", childListBody.getString("parent_file_id"))

        // 同 shareId 再次以无 /folder/ 链接打开时，不应残留旧的初始目录
        server.enqueue(json(JSONObject().put("share_title", "根目录").put("has_pwd", false)))
        server.enqueue(json(JSONObject().put("share_token", "st-root")))
        server.enqueue(json(JSONObject().put("items", JSONArray()).put("next_marker", "")))

        val rootSession = repo.createSession("https://www.alipan.com/s/DeepShare1", null, "").getOrThrow()
        repo.listFiles(rootSession, AlipanConstants.ROOT_PARENT_ID, "").getOrThrow()
        server.takeRequest() // anonymous
        server.takeRequest() // token
        val freshRootBody = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals("root", freshRootBody.getString("parent_file_id"))
    }

    @Test
    fun rejectsInvalidAndNonAlipanLinksWithoutNetworkCall() = runBlocking {
        val bad1 = repo.createSession("https://example.com/s/Abc123", null, "")
        assertTrue(bad1.exceptionOrNull() is IllegalArgumentException)

        val bad2 = repo.createSession("https://pan.quark.cn/s/Abc123", null, "")
        assertTrue(bad2.exceptionOrNull() is IllegalArgumentException)

        val bad3 = repo.createSession("这不是一个链接", null, "")
        assertTrue(bad3.exceptionOrNull() is IllegalArgumentException)

        assertEquals(0, server.requestCount)
    }

    @Test
    fun handlesInvalidExpiredAndCancelledShareErrors() = runBlocking {
        server.enqueue(
            json(JSONObject().put("code", "NotFound.ShareLink").put("message", "not found"), code = 404)
        )
        val notFound = repo.createSession("https://www.alipan.com/s/NotExist001", null, "")
        assertEquals("阿里云盘分享不存在或已失效", notFound.exceptionOrNull()?.message)

        server.enqueue(
            json(JSONObject().put("code", "ShareLink.Cancelled").put("message", "cancelled"), code = 403)
        )
        val cancelled = repo.createSession("https://www.alipan.com/s/Cancel001", null, "")
        assertEquals("该阿里云盘分享已被取消", cancelled.exceptionOrNull()?.message)
    }

    @Test
    fun unauthenticatedTransferAndDownloadFailClearlyWhileLoggedInWorks() = runBlocking {
        val dummyFile = ShareFile("f1", "demo.zip", 1024L, false, "root", "")
        val dummySession = com.yunx.app.data.network.model.ShareSession("sid", "st", "title")

        assertTrue(repo.ensureTempDir("").exceptionOrNull() is IllegalStateException)
        assertTrue(repo.transferFile(dummySession, dummyFile, "root", "").exceptionOrNull() is IllegalStateException)
        assertTrue(repo.getDownloadLink("f1", "").exceptionOrNull() is IllegalStateException)
        assertTrue(repo.getGuestShareDownloadLink(dummySession, dummyFile).exceptionOrNull() is IllegalStateException)
        assertTrue(repo.getShareDownloadLink(dummySession, dummyFile, "").exceptionOrNull() is IllegalStateException)

        // 直接分享下载成功
        server.enqueue(
            json(JSONObject().put("download_url", "https://dl.alipan.com/file/demo.zip").put("size", 1024))
        )
        val dl = repo.getShareDownloadLink(dummySession, dummyFile, "valid-token").getOrThrow()
        assertEquals("https://dl.alipan.com/file/demo.zip", dl.downloadUrl)
        assertEquals("demo.zip", dl.filename)

        // 登录态 ensureTempDir + transferFile + getDownloadLink
        server.enqueue(json(JSONObject().put("user_id", "u1").put("resource_drive_id", "res-1")))
        server.enqueue(json(JSONObject().put("items", JSONArray()).put("next_marker", "")))
        server.enqueue(json(JSONObject().put("file_id", "tmp-dir-1")))
        val tempId = repo.ensureTempDir("valid-token").getOrThrow()
        assertEquals("tmp-dir-1", tempId)

        server.enqueue(json(JSONObject().put("user_id", "u1").put("resource_drive_id", "res-1")))
        server.enqueue(
            json(
                JSONObject().put(
                    "responses",
                    JSONArray().put(JSONObject().put("id", "0").put("status", 201).put("body", JSONObject().put("file_id", "copied-1")))
                )
            )
        )
        assertEquals("copied-1", repo.transferFile(dummySession, dummyFile, tempId, "valid-token").getOrThrow())
    }

    @Test
    fun loggedInShareDownloadFallsBackToTempTransferAndCleanup() = runBlocking {
        val fakeDao = object : com.yunx.app.data.db.AlipanAccountDao {
            private val acc = com.yunx.app.data.db.AlipanAccountEntity(
                id = "alipan", accessToken = "at-live", refreshToken = "rt-live",
                defaultDriveId = "def-1", resourceDriveId = "res-1", userId = "u1", nickname = "用户"
            )
            override fun observeAccount() = kotlinx.coroutines.flow.flowOf(acc)
            override fun observeAccounts() = kotlinx.coroutines.flow.flowOf(listOf(acc))
            override suspend fun upsert(account: com.yunx.app.data.db.AlipanAccountEntity) {}
            override suspend fun getAccount() = acc
            override suspend fun getAccounts() = listOf(acc)
            override suspend fun setPrimary(id: String) {}
            override suspend fun updateRemark(id: String, remark: String) {}
            override suspend fun deleteById(id: String) {}
            override suspend fun clear() {}
        }
        val api = AlipanApi(clientProvider = { redirectToMock(server) })
        val authedRepo = AlipanResolveRepository(api, AlipanAccountRepository(fakeDao, api))
        val file = ShareFile("f-src", "movie.mp4", 4096L, false, "root", "")
        val session = com.yunx.app.data.network.model.ShareSession("sid-1", "st-1", "电影")

        // 1. 直接取分享直链被拒（非会员/受限场景）
        server.enqueue(json(JSONObject().put("code", "ForbiddenNoPermission.File").put("message", "forbidden"), code = 403))
        // 2. 查根目录已有 .yunx_temp
        server.enqueue(
            json(
                JSONObject().put(
                    "items",
                    JSONArray().put(JSONObject().put("file_id", "tmp-dir-9").put("name", AlipanConstants.TEMP_DIR_NAME).put("type", "folder"))
                ).put("next_marker", "")
            )
        )
        // 3. 转存到临时目录
        server.enqueue(
            json(
                JSONObject().put(
                    "responses",
                    JSONArray().put(JSONObject().put("id", "0").put("status", 201).put("body", JSONObject().put("file_id", "saved-fid-9")))
                )
            )
        )
        // 4. 取个人盘下载直链
        server.enqueue(json(JSONObject().put("url", "https://cdn.alipan.com/personal/movie.mp4").put("size", 4096)))

        val dl = authedRepo.getShareDownloadLink(session, file, "at-live").getOrThrow()
        assertEquals("https://cdn.alipan.com/personal/movie.mp4", dl.downloadUrl)
        assertEquals("saved-fid-9", dl.cleanupDirFid)

        // 5. 下载完成后自动清理临时文件
        server.enqueue(json(JSONObject().put("responses", JSONArray().put(JSONObject().put("id", "0").put("status", 204)))))
        authedRepo.cleanupTempDir("saved-fid-9", "at-live")
        assertEquals(5, server.requestCount)
    }

    @Test
    fun fallbackTempTransferCleansUpWhenPersonalDownloadLinkFails() = runBlocking {
        val fakeDao = object : com.yunx.app.data.db.AlipanAccountDao {
            private val acc = com.yunx.app.data.db.AlipanAccountEntity(
                id = "alipan", accessToken = "at-live", refreshToken = "rt-live",
                defaultDriveId = "def-1", resourceDriveId = "res-1", userId = "u1", nickname = "用户"
            )
            override fun observeAccount() = kotlinx.coroutines.flow.flowOf(acc)
            override fun observeAccounts() = kotlinx.coroutines.flow.flowOf(listOf(acc))
            override suspend fun upsert(account: com.yunx.app.data.db.AlipanAccountEntity) {}
            override suspend fun getAccount() = acc
            override suspend fun getAccounts() = listOf(acc)
            override suspend fun setPrimary(id: String) {}
            override suspend fun updateRemark(id: String, remark: String) {}
            override suspend fun deleteById(id: String) {}
            override suspend fun clear() {}
        }
        val api = AlipanApi(clientProvider = { redirectToMock(server) })
        val authedRepo = AlipanResolveRepository(api, AlipanAccountRepository(fakeDao, api))
        val file = ShareFile("f-broken", "broken.zip", 2048L, false, "root", "")
        val session = com.yunx.app.data.network.model.ShareSession("sid-2", "st-2", "损坏文件")

        // 1. 直接取分享直链被拒
        server.enqueue(json(JSONObject().put("code", "ForbiddenNoPermission.File").put("message", "forbidden"), code = 403))
        // 2. 根目录已有 .yunx_temp
        server.enqueue(
            json(
                JSONObject().put(
                    "items",
                    JSONArray().put(JSONObject().put("file_id", "tmp-dir-2").put("name", AlipanConstants.TEMP_DIR_NAME).put("type", "folder"))
                ).put("next_marker", "")
            )
        )
        // 3. 转存成功
        server.enqueue(
            json(
                JSONObject().put(
                    "responses",
                    JSONArray().put(JSONObject().put("id", "0").put("status", 201).put("body", JSONObject().put("file_id", "saved-fid-2")))
                )
            )
        )
        // 4. 取个人盘直链失败
        server.enqueue(json(JSONObject().put("code", "InternalError").put("message", "server busy"), code = 500))
        // 5. 自动清理刚转存的临时文件
        server.enqueue(json(JSONObject().put("responses", JSONArray().put(JSONObject().put("id", "0").put("status", 204)))))

        val result = authedRepo.getShareDownloadLink(session, file, "at-live")
        assertTrue(result.isFailure)
        assertEquals(5, server.requestCount)
        server.takeRequest() // direct share download
        server.takeRequest() // list root
        server.takeRequest() // copy to temp dir
        server.takeRequest() // get personal download url
        val deleteReq = server.takeRequest()
        val deleteBody = JSONObject(deleteReq.body.readUtf8())
        assertEquals("file", deleteBody.getString("resource"))
        val req0 = deleteBody.getJSONArray("requests").getJSONObject(0)
        assertEquals("/file/delete", req0.getString("url"))
        assertEquals("saved-fid-2", req0.getJSONObject("body").getString("file_id"))
    }
}
