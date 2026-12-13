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
 * 下载页右键「复制直链」实际复制的值。
 *
 * 百度 P2P 任务的 `download_task.url` 在库里是 `baidu-p2p://` + 密文（见 [DownloadManager] 的
 * encodeTaskUrl）。复制时必须先解密回**明文快照**：
 * - 复制密文没有任何用处（换台机器/换个入口都解不开）；
 * - 明文快照本身就能表达整条任务（fgid/uid/加密 key/明文 CDN 候选），
 *   快照里的分片解密密钥按作者意见保留，允许随快照一起复制；
 * - 解不开（凭证密钥失效 / 数据损坏）时退回原始值，保证复制动作始终有结果。
 */
object BaiduP2pTaskUrl {

    /** 与 [DownloadManager.encodeTaskUrl] 写库时使用的 AAD 必须一致 */
    private const val PURPOSE = "download.baiduP2p"

    fun copyableTaskUrl(storedUrl: String): String = resolve(storedUrl, FileCredentialCipher())

    /** 测试可注入假 cipher；生产入口是 [copyableTaskUrl]。 */
    internal fun resolve(storedUrl: String, cipher: CredentialCipher): String {
        if (!BaiduP2pSpec.isP2p(storedUrl)) return storedUrl
        val payload = storedUrl.removePrefix(BaiduP2pSpec.PREFIX)
        if (!cipher.isEncrypted(payload)) return storedUrl
        val decrypted = runCatching { cipher.decrypt(payload, PURPOSE) }.getOrNull()
            ?: return storedUrl
        return BaiduP2pSpec.PREFIX + decrypted
    }
}
