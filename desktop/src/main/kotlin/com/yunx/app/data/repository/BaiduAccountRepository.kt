package com.yunx.app.data.repository

import com.yunx.app.data.db.BaiduAccountDao
import com.yunx.app.data.db.BaiduAccountEntity
import com.yunx.app.data.db.resolveAccountSlot
import com.yunx.app.data.download.DownloadPlatform
import com.yunx.app.data.network.BaiduApi
import com.yunx.app.data.network.BaiduConstants
import com.yunx.app.util.CookieCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * 百度账号数据仓库：Room 持久化 + 网络验证（gettemplatevariable 拿昵称）。
 */
class BaiduAccountRepository(
    private val dao: BaiduAccountDao,
    private val api: BaiduApi
) {

    fun observeAccount(): Flow<BaiduAccountEntity?> = dao.observeAccount()

    suspend fun getAccount(): BaiduAccountEntity? = dao.getAccount()

    /** 该平台全部账号可用的凭证（主账号在前）：多账号下载（实验性 C1）轮换取链用 */
    suspend fun allCredentials(): List<String> =
        dao.getAccounts().map { it.cookie }.filter { it.isNotBlank() }

    /** 退出登录：清理 JCEF Cookie + 清除本地记录 + 清空 bdstoken 缓存 */
    suspend fun logoutBaidu() {
        CookieCleaner.clearCookiesForDomains(listOf("pan.baidu.com", "yun.baidu.com", "baidu.com"))
        api.clearSessionCache()
        dao.clear()
    }

    /**
     * 校验 Cookie 有效性，**校验通过才落库**（上游 #317）。
     *
     * 不能用默认昵称兜底保存：`gettemplatevariable` 返回 null（errno=-6 或请求失败）说明登录态
     * 还没生效，此时落库会让用户回到账号页立刻看到「errno=-6，登录已失效」。
     * 校验通过后清空 bdstoken 缓存，避免旧账号的 bdstoken 跨账号复用导致 errno=-6。
     */
    suspend fun saveBaiduAccount(cookie: String, newAccount: Boolean = false): Boolean {
        if (!BaiduConstants.isValidCookie(cookie)) return false
        api.clearSessionCache()
        val nickname = api.fetchNickname(cookie) ?: return false
        val slot = resolveAccountSlot(DownloadPlatform.BAIDU, dao.getAccount(), newAccount)
        dao.upsert(
            BaiduAccountEntity(
                id = slot.id,
                cookie = cookie,
                nickname = nickname.ifBlank { "百度用户" },
                isPrimary = slot.isPrimary,
                remark = slot.remark
            )
        )
        return true
    }
}