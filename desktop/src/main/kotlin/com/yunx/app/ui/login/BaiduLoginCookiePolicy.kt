package com.yunx.app.ui.login

import com.yunx.app.data.network.BaiduConstants

/** 登录跳转分步写 Cookie：页面加载或凭证变化后重新计数，连续两次完整样本才可验证。 */
internal class BaiduLoginCookiePolicy {
    private var candidate = ""
    private var stableSamples = 0

    fun sample(cookie: String?, pageLoading: Boolean): String? {
        val cleaned = BaiduConstants.sanitizeCookie(cookie)
        // 登录完成态必须是 BDUSS + STOKEN：只给 BDUSS 时个人盘接口会返回 errno=-6。
        // （已保存账号的可用性判定用的是宽松的 hasLoginCookie，不要混用）
        if (pageLoading || !BaiduConstants.isCompleteLoginCookie(cleaned)) {
            candidate = ""
            stableSamples = 0
            return null
        }
        stableSamples = if (cleaned == candidate) stableSamples + 1 else 1
        candidate = cleaned
        return cleaned.takeIf { stableSamples >= 2 }
    }
}
