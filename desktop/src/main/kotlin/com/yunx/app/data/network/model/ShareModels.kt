package com.yunx.app.data.network.model

/**
 * 分享解析会话（一次解析流程的凭证）。
 */
data class ShareSession(
    val shareId: String,
    val stoken: String,
    val title: String
)

/**
 * 分享 Token 响应（4.1 接口）。
 */
data class ShareToken(
    val stoken: String,
    val title: String,
    val firstFid: String
)

/**
 * 分享文件/目录项。
 *
 * @param modifyTime 修改时间，各平台原始格式（百度 `server_mtime` 为 10 位秒级时间戳）；
 *   展示前统一走 [com.yunx.app.util.FileTimeFormat]。
 * @param createTime 创建时间，目前由百度 `server_ctime` 提供；其它平台留空表示未知。
 */
data class ShareFile(
    val fid: String,
    val fname: String,
    val fsize: Long,
    val isdir: Boolean,
    val pdirFid: String,
    val fidToken: String,
    val modifyTime: String = "",
    /**
     * 服务端原始文件 ID（如百度 `fs_id`）。仅当 [fid] 因导航需要被换成路径等标识时填写：
     * 百度分享列表里目录的 [fid] 是分享内路径，而转存接口要求的是数字 `fs_id`（见 #104）。
     */
    val sourceFid: String = "",
    val createTime: String = ""
)

/**
 * 分享信息（云盘功能：创建分享后查询得到的链接与提取码）。
 * @param warning 非致命提示：分享已创建但某个后续设置没生效（如 115 改有效期失败）。
 *   界面在弹分享结果的同时用 Snackbar 展示；为空表示一切正常。
 */
data class ShareInfo(
    val shareUrl: String,
    val passcode: String,
    val pwdId: String,
    val title: String,
    val expiredType: Int,
    val warning: String? = null
)

/**
 * 网盘空间详情（总容量 / 已用，单位字节）。
 */
data class QuotaInfo(
    val used: Long,
    val total: Long,
    val usedInTrash: Long = 0L
)

/**
 * 下载直链。
 * @param cleanupDirFid 下载完成后需删除的临时转存子目录 fid（根治夸克去重返回已删 fid）；null 表示无需清理
 */
data class DownloadLink(
    val fid: String,
    val filename: String,
    val downloadUrl: String,
    val size: Long,
    val cleanupDirFid: String? = null,
    /** 是否为 HLS（m3u8）转码流地址：下载走 HLS 分片合并路径（UC play 绕过会员墙） */
    val isHls: Boolean = false,
    /**
     * 游客（未登录）直链携带的游客态 Cookie（如夸克/UC 的 `__pugs=xxx`）。
     * 登录态直链为空串 —— 那时下载用登录 Cookie（见 ResolveViewModel.enqueueDownload）；
     * 游客态下登录 Cookie 不存在，只能靠这份令牌过 CDN 校验（缺了夸克返回 412、UC 返回 403）。
     */
    val guestCookie: String = "",
    /** 直链下载需携带的精确 Referer（如阿里云盘 OSS4 `x-oss-additional-headers=referer` 签名校验）；空串表示由调用方使用平台默认值 */
    val referer: String = ""
)

/** UC 转码播放流（绕过非会员视频下载被换成宣传片的问题；url 为 m3u8/fmp4 分片地址） */
data class PlayLink(
    val url: String,
    val resolution: String,
    val format: String,
    val isHls: Boolean
)
