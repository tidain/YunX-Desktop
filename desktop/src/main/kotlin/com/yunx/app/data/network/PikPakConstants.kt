package com.yunx.app.data.network

import java.security.MessageDigest
import java.util.UUID

/**
 * PikPak 云盘常量。
 *
 * 与迅雷云盘底层 Drive API 同源（`user.mypikpak.com` + `api-drive.mypikpak.com`）。
 * 公开客户端参数与签名盐参考 Alist / OpenList 社区实现。
 */
object PikPakConstants {

    /** 认证 / 验证码 / 用户信息主机 */
    const val AUTH_BASE = "https://user.mypikpak.com"

    /** 网盘文件 / 分享 / 任务主机 */
    const val DRIVE_BASE = "https://api-drive.mypikpak.com"

    /** 网页版客户端标识 */
    const val CLIENT_ID = "YUMx5nI8ZU8Ap8pm"
    const val CLIENT_VERSION = "2.0.0"
    const val PACKAGE_NAME = "mypikpak.com"

    /** 桌面浏览器 UA */
    const val WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/132.0.0.0 Safari/537.36"

    /**
     * captcha_sign 盐链（WebAlgorithms，与 Alist 最新源码保持一致）。
     * 如遇服务端轮换返回 captcha_invalid，仍可通过 JCEF 网页登录或手动粘贴 refresh_token 使用。
     */
    val CAPTCHA_SALTS = listOf(
        "C9qPpZLN8ucRTaTiUMWYS9cQvWOE",
        "+r6CQVxjzJV6LCV",
        "F",
        "pFJRC",
        "9WXYIDGrwTCz2OiVlgZa90qpECPD6olt",
        "/750aCr4lm/Sly/c",
        "RB+DT/gZCrbV",
        "",
        "CyLsf7hdkIRxRm215hl",
        "7xHvLi2tOYP0Y92b",
        "ZGTXXxu8E/MIWaEDB+Sm/",
        "1UI3",
        "E7fP5Pfijd+7K+t6Tg/NhuLq0eEUVChpJSkrKxpO",
        "ihtqpG6FMt65+Xk+tWUH2",
        "NhXXU9rg4XXdzo7u5o"
    )

    // ---------- 认证端点 ----------
    const val CAPTCHA_INIT_URL = "$AUTH_BASE/v1/shield/captcha/init"
    const val SIGNIN_URL = "$AUTH_BASE/v1/auth/signin"
    const val TOKEN_URL = "$AUTH_BASE/v1/auth/token"
    const val USER_ME_URL = "$AUTH_BASE/v1/user/me"

    // ---------- 网盘端点 ----------
    const val ABOUT_URL = "$DRIVE_BASE/drive/v1/about"
    const val FILES_URL = "$DRIVE_BASE/drive/v1/files"
    const val BATCH_TRASH_URL = "$DRIVE_BASE/drive/v1/files:batchTrash"
    const val BATCH_DELETE_URL = "$DRIVE_BASE/drive/v1/files:batchDelete"
    const val SHARE_URL = "$DRIVE_BASE/drive/v1/share"
    const val SHARE_DETAIL_URL = "$DRIVE_BASE/drive/v1/share/detail"
    const val SHARE_RESTORE_URL = "$DRIVE_BASE/drive/v1/share/restore"
    const val TASKS_URL = "$DRIVE_BASE/drive/v1/tasks"

    /** 临时转存目录前缀（下载完成后清理） */
    const val TEMP_DIR_PREFIX = "YunX临时转存_"

    /** 官方网页登录地址（用于 JCEF 内嵌登录） */
    const val WEB_LOGIN_URL = "https://mypikpak.com/drive/login"

    /** 生成新的 32 位十六进制设备 ID（每账号固定一次并持久化） */
    fun newDeviceId(): String = UUID.randomUUID().toString().replace("-", "")

    /** 计算 captcha_sign（"1." + 链式 MD5） */
    fun buildCaptchaSign(
        deviceId: String,
        timestamp: String,
        clientId: String = CLIENT_ID,
        clientVersion: String = CLIENT_VERSION,
        packageName: String = PACKAGE_NAME
    ): String {
        var acc = clientId + clientVersion + packageName + deviceId + timestamp
        for (salt in CAPTCHA_SALTS) {
            acc = md5(acc + salt)
        }
        return "1.$acc"
    }

    private fun md5(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
