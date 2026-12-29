package com.yunx.app.data.repository

import com.yunx.app.data.db.AlipanAccountDao
import com.yunx.app.data.db.AlipanAccountEntity
import com.yunx.app.data.db.SecureAccountDaos
import com.yunx.app.data.network.AlipanApi
import com.yunx.app.data.network.AlipanApiException
import com.yunx.app.data.network.AlipanConstants
import com.yunx.app.data.security.CredentialCipher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 阿里云盘账号仓库测试：凭证解析、多账号、自动续期、401 自动重试与列级加密。 */
class AlipanAccountRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var dao: InMemoryAlipanDao
    private lateinit var api: AlipanApi
    private lateinit var repo: AlipanAccountRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dao = InMemoryAlipanDao()
        api = AlipanApi(clientProvider = { redirectToMock(server) })
        repo = AlipanAccountRepository(dao, api)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun redirectToMock(server: MockWebServer): OkHttpClient {
        val base = server.url("/")
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val url = req.url.newBuilder().scheme(base.scheme).host(base.host).port(base.port).build()
                chain.proceed(req.newBuilder().url(url).build())
            }
            .build()
    }

    private fun json(obj: JSONObject, code: Int = 200): MockResponse =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(obj.toString())

    @Test
    fun parsesRefreshTokenJwtAndLocalStorageJson() {
        val rt = AlipanAccountRepository.parseCredentialInput("  rt_abcdef1234567890  ")
        assertEquals("rt_abcdef1234567890", rt.refreshToken)
        assertEquals("", rt.accessToken)

        val jwt = AlipanAccountRepository.parseCredentialInput("Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig")
        assertEquals("eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig", jwt.accessToken)
        assertEquals("", jwt.refreshToken)

        val jsonCred = AlipanAccountRepository.parseCredentialInput(
            JSONObject()
                .put("refresh_token", "rt-99")
                .put("access_token", "at-99")
                .put("user_id", "u99")
                .put("nick_name", "小云")
                .put("default_drive_id", "d-def")
                .put("resource_drive_id", "d-res")
                .toString()
        )
        assertEquals("rt-99", jsonCred.refreshToken)
        assertEquals("at-99", jsonCred.accessToken)
        assertEquals("u99", jsonCred.userId)
        assertEquals("小云", jsonCred.nickname)
        assertEquals("d-res", jsonCred.resourceDriveId)

        assertTrue(runCatching { AlipanAccountRepository.parseCredentialInput("   ") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { AlipanAccountRepository.parseCredentialInput("{broken") }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun loginWithRefreshTokenSupportsMultipleAccountsWithoutOverwrite() = runBlocking {
        server.enqueue(
            json(
                JSONObject()
                    .put("access_token", "at-1")
                    .put("refresh_token", "rt-1-new")
                    .put("user_id", "u1")
                    .put("nick_name", "账号一")
                    .put("default_drive_id", "drv-1")
                    .put("resource_drive_id", "res-1")
            )
        )
        val acc1 = repo.loginWithInput("rt-1-old").getOrThrow()
        assertEquals("alipan", acc1.id)
        assertEquals("res-1", repo.activeDriveId(acc1))
        assertEquals("账号一", acc1.nickname)

        server.enqueue(
            json(
                JSONObject()
                    .put("access_token", "at-2")
                    .put("refresh_token", "rt-2-new")
                    .put("user_id", "u2")
                    .put("nick_name", "账号二")
                    .put("default_drive_id", "drv-2")
                    .put("resource_drive_id", "res-2")
            )
        )
        val acc2 = repo.loginWithInput("rt-2-old", newAccount = true).getOrThrow()
        assertTrue(acc2.id.startsWith("alipan-"))
        assertTrue(!acc2.isPrimary)
        assertEquals("alipan", repo.getAccount()?.id)
        assertEquals("账号一", repo.getAccount()?.nickname)
        assertEquals(2, repo.getAccounts().size)
        assertEquals(listOf("at-1", "at-2"), repo.allCredentials())
    }

    @Test
    fun reloginSameUserUpdatesExistingRowAndPreservesRemark() = runBlocking {
        dao.upsert(
            AlipanAccountEntity(
                id = "alipan",
                accessToken = "old-at",
                refreshToken = "old-rt",
                defaultDriveId = "drv-1",
                resourceDriveId = "res-1",
                userId = "u1",
                nickname = "账号一",
                isPrimary = true,
                remark = "主号备注"
            )
        )
        server.enqueue(
            json(
                JSONObject()
                    .put("access_token", "new-at")
                    .put("refresh_token", "new-rt")
                    .put("user_id", "u1")
                    .put("nick_name", "账号一改名")
                    .put("default_drive_id", "drv-1")
                    .put("resource_drive_id", "res-1")
            )
        )

        val updated = repo.loginWithInput("rt-old", newAccount = false).getOrThrow()
        assertEquals("alipan", updated.id)
        assertEquals("主号备注", updated.remark)
        assertTrue(updated.isPrimary)
        assertEquals("new-at", updated.accessToken)
        assertEquals(1, repo.getAccounts().size)
    }

    @Test
    fun withFreshAccountRefreshesOn401AndPersistsRotatedTokens() = runBlocking {
        dao.upsert(
            AlipanAccountEntity(
                id = "alipan",
                accessToken = "expired-at",
                refreshToken = "rt-old",
                defaultDriveId = "drv-1",
                resourceDriveId = "res-1",
                userId = "u1",
                nickname = "测试号",
                updatedAt = System.currentTimeMillis()
            )
        )
        server.enqueue(
            json(
                JSONObject()
                    .put("access_token", "fresh-at")
                    .put("refresh_token", "rt-rotated")
                    .put("user_id", "u1")
                    .put("nick_name", "测试号")
                    .put("default_drive_id", "drv-1")
                    .put("resource_drive_id", "res-1")
            )
        )

        var attempts = 0
        val usedToken = repo.withFreshAccount { acc ->
            attempts++
            if (acc.accessToken == "expired-at") {
                throw AlipanApiException("expired", code = "AccessTokenInvalid")
            }
            acc.accessToken
        }.getOrThrow()

        assertEquals(2, attempts)
        assertEquals("fresh-at", usedToken)
        assertEquals("rt-rotated", dao.getAccount()?.refreshToken)
    }

    @Test
    fun ensureValidAccountAutoRefreshesStaleToken() = runBlocking {
        dao.upsert(
            AlipanAccountEntity(
                id = "alipan",
                accessToken = "old-at",
                refreshToken = "rt-stale",
                defaultDriveId = "drv-1",
                resourceDriveId = "res-1",
                userId = "u1",
                nickname = "旧会话",
                updatedAt = System.currentTimeMillis() - AlipanConstants.TOKEN_REFRESH_INTERVAL_MS - 10_000L
            )
        )
        server.enqueue(
            json(
                JSONObject()
                    .put("access_token", "new-at")
                    .put("refresh_token", "rt-new")
                    .put("user_id", "u1")
                    .put("default_drive_id", "drv-1")
                    .put("resource_drive_id", "res-1")
            )
        )

        val ensured = repo.ensureAccessToken()
        assertEquals("new-at", ensured)
        assertEquals("rt-new", dao.getAccount()?.refreshToken)
    }

    @Test
    fun secureAlipanDaoEncryptsTokensAndPreservesRowOnBadKey() = runBlocking {
        val raw = InMemoryAlipanDao()
        val cipher = PrefixCipher(failDecrypt = false)
        val secure = SecureAccountDaos.alipan(raw, cipher)

        secure.upsert(
            AlipanAccountEntity(
                id = "alipan",
                accessToken = "secret-at",
                refreshToken = "secret-rt",
                defaultDriveId = "drv",
                resourceDriveId = "res",
                userId = "u1",
                nickname = "加密测试"
            )
        )
        val storedRaw = raw.getAccount()!!
        assertNotEquals("secret-at", storedRaw.accessToken)
        assertNotEquals("secret-rt", storedRaw.refreshToken)

        val readPlain = secure.getAccount()!!
        assertEquals("secret-at", readPlain.accessToken)
        assertEquals("secret-rt", readPlain.refreshToken)

        // 坏密钥读取返回 null，但绝不删除底层密文行
        val brokenSecure = SecureAccountDaos.alipan(raw, PrefixCipher(failDecrypt = true))
        assertNull(brokenSecure.getAccount())
        assertEquals(1, raw.getAccounts().size)
    }

    @Test
    fun ensureValidAccountBackfillsMissingResourceDriveIdForExistingAccount() = runBlocking {
        dao.upsert(
            AlipanAccountEntity(
                id = "alipan",
                accessToken = "valid-at",
                refreshToken = "valid-rt",
                defaultDriveId = "drv-bak-legacy",
                resourceDriveId = "",
                userId = "u-legacy",
                nickname = "老账号",
                updatedAt = System.currentTimeMillis()
            )
        )
        // user/get 未返回 resource_drive_id，driveMigrate 补回真实资源库 ID
        server.enqueue(
            json(
                JSONObject()
                    .put("user_id", "u-legacy")
                    .put("nick_name", "老账号")
                    .put("default_drive_id", "drv-bak-legacy")
            )
        )
        server.enqueue(
            json(
                JSONObject()
                    .put("backup_drive_id", "drv-bak-legacy")
                    .put("resource_drive_id", "drv-res-backfilled")
            )
        )

        val acc1 = repo.ensureValidAccount().getOrThrow()
        assertEquals("drv-res-backfilled", acc1.resourceDriveId)
        assertEquals("drv-res-backfilled", dao.getAccount()?.resourceDriveId)
        assertEquals(2, server.requestCount)

        // 二次调用不再发起重复补全请求
        val acc2 = repo.ensureValidAccount().getOrThrow()
        assertEquals("drv-res-backfilled", acc2.resourceDriveId)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun ensureValidAccountRetriesBackfillAfterTransientFailure() = runBlocking {
        dao.upsert(
            AlipanAccountEntity(
                id = "alipan",
                accessToken = "valid-at",
                refreshToken = "valid-rt",
                defaultDriveId = "drv-bak-legacy",
                resourceDriveId = "",
                userId = "u-legacy",
                nickname = "老账号",
                updatedAt = System.currentTimeMillis()
            )
        )
        // 首次补全遇到服务端瞬时错误（user 域与回退 api 域均失败），不能把失败永久记为已尝试
        server.enqueue(json(JSONObject().put("code", "InternalError").put("message", "busy"), code = 500))
        server.enqueue(json(JSONObject().put("code", "InternalError").put("message", "busy"), code = 500))
        val first = repo.ensureValidAccount().getOrThrow()
        assertEquals("", first.resourceDriveId)
        assertEquals(2, server.requestCount)

        // 后续调用应能重试补全成功
        server.enqueue(
            json(
                JSONObject()
                    .put("user_id", "u-legacy")
                    .put("nick_name", "老账号")
                    .put("default_drive_id", "drv-bak-legacy")
            )
        )
        server.enqueue(
            json(
                JSONObject()
                    .put("backup_drive_id", "drv-bak-legacy")
                    .put("resource_drive_id", "drv-res-retried")
            )
        )
        val second = repo.ensureValidAccount().getOrThrow()
        assertEquals("drv-res-retried", second.resourceDriveId)
        assertEquals("drv-res-retried", dao.getAccount()?.resourceDriveId)
        assertEquals(4, server.requestCount)
    }

    private class PrefixCipher(private val failDecrypt: Boolean) : CredentialCipher {
        override fun encrypt(plain: String, aad: String): String = "ENC:$aad:$plain"
        override fun decrypt(stored: String, aad: String): String {
            if (failDecrypt) throw IllegalStateException("key unavailable")
            return stored.removePrefix("ENC:$aad:")
        }
        override fun isEncrypted(stored: String): Boolean = stored.startsWith("ENC:")
    }

    private class InMemoryAlipanDao : AlipanAccountDao {
        private val rows = MutableStateFlow<List<AlipanAccountEntity>>(emptyList())
        override fun observeAccount(): Flow<AlipanAccountEntity?> = rows.map { it.firstOrNull { a -> a.isPrimary } ?: it.firstOrNull() }
        override fun observeAccounts(): Flow<List<AlipanAccountEntity>> = rows
        override suspend fun upsert(account: AlipanAccountEntity) {
            val others = rows.value.filterNot { it.id == account.id }.map { if (account.isPrimary) it.copy(isPrimary = false) else it }
            rows.value = if (account.isPrimary) listOf(account) + others else others + account
        }
        override suspend fun getAccount(): AlipanAccountEntity? = rows.value.firstOrNull { it.isPrimary } ?: rows.value.firstOrNull()
        override suspend fun getAccounts(): List<AlipanAccountEntity> = rows.value
        override suspend fun setPrimary(id: String) {
            rows.value = rows.value.map { it.copy(isPrimary = it.id == id) }.sortedByDescending { it.isPrimary }
        }
        override suspend fun updateRemark(id: String, remark: String) {
            rows.value = rows.value.map { if (it.id == id) it.copy(remark = remark) else it }
        }
        override suspend fun deleteById(id: String) {
            rows.value = rows.value.filterNot { it.id == id }
        }
        override suspend fun clear() {
            rows.value = emptyList()
        }
    }
}
