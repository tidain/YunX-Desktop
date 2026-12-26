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

package com.yunx.app.data.download

import com.yunx.app.data.network.BaiduP2pSpec
import com.yunx.app.data.security.CredentialCipher
import com.yunx.app.data.security.FileCredentialCipher

/**
 * 百度 P2P 快照可能包含分片解密密钥，仅在用户确认复制后解密。
 * 无法解密或解析时返回 null，避免把无效快照写入剪贴板。
 */
object BaiduP2pTaskUrl {

    /** 与 [DownloadManager.encodeTaskUrl] 写库时使用的 AAD 必须一致 */
    private const val PURPOSE = "download.baiduP2p"

    fun copyableTaskUrl(storedUrl: String): String? = resolve(storedUrl, FileCredentialCipher())

    /** 测试可注入假 cipher；生产入口是 [copyableTaskUrl]。 */
    internal fun resolve(storedUrl: String, cipher: CredentialCipher): String? {
        if (!BaiduP2pSpec.isP2p(storedUrl)) return storedUrl
        val payload = storedUrl.removePrefix(BaiduP2pSpec.PREFIX)
        val snapshot = if (cipher.isEncrypted(payload)) {
            val decrypted = runCatching { cipher.decrypt(payload, PURPOSE) }.getOrNull() ?: return null
            BaiduP2pSpec.PREFIX + decrypted
        } else storedUrl
        return snapshot.takeIf { BaiduP2pSpec.decode(it) != null }
    }
}
