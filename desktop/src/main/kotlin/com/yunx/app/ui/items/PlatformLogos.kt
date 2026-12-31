package com.yunx.app.ui.items

import com.yunx.app.data.network.video.VideoPlatform

/**
 * 视频平台 Logo 资源名（资源文件在 `src/main/resources/platform_logos/`，200×200 PNG）。
 *
 * 与上游的差异：Android 用 `@DrawableRes` + `R.drawable.*`；桌面没有 R 类，
 * Compose Desktop 的 `painterResource(String)` 直接按 classpath 路径取图，所以这里返回资源名。
 *
 * ★ 渲染约定与上游一致：**按 Logo 自身形状原样画**（不裁圆、不垫底色）。
 * ★ 换图只要覆盖同名 PNG，不用改代码；新增平台在这里补一行。
 */
fun VideoPlatform.logoAsset(): String = when (this) {
    VideoPlatform.DOUYIN -> "platform_logos/douyin.png"
    VideoPlatform.XHS -> "platform_logos/xhs.png"
    VideoPlatform.KUAISHOU -> "platform_logos/kuaishou.png"
    VideoPlatform.WEIBO -> "platform_logos/weibo.png"
    VideoPlatform.ACFUN -> "platform_logos/acfun.png"
    VideoPlatform.BILIBILI -> "platform_logos/bilibili.png"
    VideoPlatform.PIXIV -> "platform_logos/pixiv.png"
}

/**
 * 网盘平台 Logo 资源名（资源文件在 `src/main/resources/platform_logos/`，200×200 PNG）。
 *
 * ★ 来源：随上游手机端 YunX 仓库（CYQawa/YunX）的 `app/src/main/res/drawable/logo_*.png`
 *   打包进桌面端，不依赖运行时联网加载。原始文件名 → 桌面资源名：
 *   `夸克网盘.png`→`quark.png`、`UC网盘.png`→`uc.png`、`迅雷.png`→`xunlei.png`、
 *   `百度网盘.png`→`baidu.png`、`中国移动云盘.png`→`c139.png`、`123云盘.png`→`123pan.png`、
 *   `115网盘`→`pan115.png`、`光鸭云盘.png`→`guangya.png`、`蓝奏云优享版.png`→`ilanzou.png`、
 *   `蓝奏云盘.png`→`lanzou.png`、`github.png`→`github.png`。
 * ★ 渲染约定与视频 Logo 一致：按 Logo 自身形状原样画（不裁圆、不垫底色）；未登录整体降透明度。
 * ★ 参数是网盘卡片的 `DriveAccount.id`（即 `SharePlatform.name` 的小写形式）；
 *   查不到返回 null，调用方退回文字首字（新增平台忘了配图只是显示朴素，不会空一块）。
 */
fun drivePlatformLogoAsset(platformId: String): String? = when (platformId.lowercase()) {
    "quark" -> "platform_logos/quark.png"
    "uc" -> "platform_logos/uc.png"
    "xunlei" -> "platform_logos/xunlei.png"
    "baidu" -> "platform_logos/baidu.png"
    "c139" -> "platform_logos/c139.png"
    "pan123" -> "platform_logos/123pan.png"
    "pan115" -> "platform_logos/pan115.png"
    "guangya" -> "platform_logos/guangya.png"
    "pikpak" -> "platform_logos/pikpak.png"
    "ilanzou" -> "platform_logos/ilanzou.png"
    "lanzou" -> "platform_logos/lanzou.png"
    "github" -> "platform_logos/github.png"
    else -> null
}
