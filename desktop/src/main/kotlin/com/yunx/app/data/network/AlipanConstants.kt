package com.yunx.app.data.network

/**
 * 阿里云盘常量（覆盖分享解析、认证刷新、个人云盘浏览与管理、转存、创建分享与直链下载）。
 */
object AlipanConstants {

    const val API_BASE = "https://api.alipan.com"
    const val USER_BASE = "https://user.alipan.com"
    const val USER_BASE_LEGACY = "https://user.aliyundrive.com"
    const val AUTH_BASE = "https://auth.alipan.com"
    const val WEB_SITE = "https://www.alipan.com"
    const val WEB_LOGIN_URL = "$WEB_SITE/drive/file/all"
    const val ORIGIN = WEB_SITE
    const val REFERER = "$WEB_SITE/"
    /** 阿里云盘 OSS 直链下载签名绑定的 Referer 候选（带末尾斜杠）：实测部分节点签发旧域名 aliyundrive.com/，部分签发 alipan.com/ */
    const val DOWNLOAD_REFERER_PRIMARY = "https://www.aliyundrive.com/"
    const val DOWNLOAD_REFERER_FALLBACK = "https://www.alipan.com/"
    val DOWNLOAD_REFERERS: List<String> = listOf(DOWNLOAD_REFERER_PRIMARY, DOWNLOAD_REFERER_FALLBACK)
    const val X_CANARY = "client=web,app=share,version=v2.3.1"
    const val CLOUD_CANARY = "client=web,app=adrive,version=v6.8.12"
    const val SECP_APP_ID = "5dde4e1bdf9e4966b387ba58f4b3fdc3"

    const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    // ---------- 认证与用户信息 ----------
    const val AUTH_TOKEN = "$AUTH_BASE/v2/account/token"
    /** 用户域 /v2/user/get：相比 api 域会一并返回 backup_drive_id 与 resource_drive_id */
    const val USER_GET_EXT = "$USER_BASE/v2/user/get"
    const val USER_GET = "$API_BASE/v2/user/get"
    /** 官方前端补取资源库 / 备份盘 ID 的端点（user/get 未返回 resource_drive_id 时兜底） */
    const val DRIVE_MIGRATE = "$USER_BASE/v2/user/driveMigrate"
    const val DRIVE_MIGRATE_LEGACY = "$USER_BASE_LEGACY/v2/user/driveMigrate"
    const val PERSONAL_INFO = "$API_BASE/v2/databox/get_personal_info"
    const val DRIVE_CAPACITY = "$API_BASE/adrive/v1/user/driveCapacityDetails"
    const val CREATE_SESSION = "$API_BASE/users/v1/users/device/create_session"

    // ---------- 分享解析端点 ----------
    const val SHARE_BY_ANONYMOUS = "$API_BASE/adrive/v3/share_link/get_share_by_anonymous"
    const val SHARE_TOKEN = "$API_BASE/v2/share_link/get_share_token"
    const val SHARE_FILE_LIST = "$API_BASE/adrive/v2/file/list_by_share"
    const val SHARE_DOWNLOAD_URL = "$API_BASE/v2/file/get_share_link_download_url"
    const val SHARE_CREATE = "$API_BASE/adrive/v2/share_link/create"

    // ---------- 个人云盘文件管理端点 ----------
    const val FILE_LIST = "$API_BASE/adrive/v3/file/list"
    const val FILE_SEARCH = "$API_BASE/adrive/v3/file/search"
    const val FILE_CREATE_WITH_FOLDERS = "$API_BASE/adrive/v2/file/createWithFolders"
    const val FILE_UPDATE = "$API_BASE/v3/file/update"
    const val FILE_TRASH = "$API_BASE/v2/recyclebin/trash"
    const val FILE_DELETE = "$API_BASE/v3/file/delete"
    const val FILE_DOWNLOAD_URL = "$API_BASE/v2/file/get_download_url"
    const val BATCH = "$API_BASE/adrive/v4/batch"

    /** 根目录 parent_file_id */
    const val ROOT_PARENT_ID = "root"

    /** 分享转存临时目录名称（登录态一键下载回退转存时使用） */
    const val TEMP_DIR_NAME = ".yunx_temp"

    /** 单页拉取条目数（官方上限 200，取 100 兼顾单次响应体积与翻页次数） */
    const val PAGE_LIMIT = 100

    /** 自动翻页最大页数（防异常游标导致死循环） */
    const val MAX_PAGES = 100

    /** 分享下载直链默认有效期（秒） */
    const val DOWNLOAD_URL_EXPIRE_SEC = 600

    /** 个人盘下载直链默认有效期（秒） */
    const val PERSONAL_DOWNLOAD_URL_EXPIRE_SEC = 14400

    /** access_token 刷新间隔阈值（90 分钟，官方有效期约 2 小时） */
    const val TOKEN_REFRESH_INTERVAL_MS = 90L * 60L * 1000L

    /** 设备签名会话有效期（服务端约 25 分钟，提前 1 分钟自动续签） */
    const val DEVICE_SESSION_TTL_MS = 24L * 60L * 1000L

    /** 阿里云盘分享链接中可选的子目录路径：/s/{shareId}/folder/{folderId} */
    private val folderIdRegex =
        Regex("""(?:^|[/.])(?:alipan|aliyundrive)\.com/s/[A-Za-z0-9_-]+/folder/([A-Za-z0-9_-]+)""", RegexOption.IGNORE_CASE)

    /** 从分享链接或文案中提取初始子目录 folderId（未指定目录时返回 null）。 */
    fun extractFolderId(text: String): String? =
        folderIdRegex.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
}
