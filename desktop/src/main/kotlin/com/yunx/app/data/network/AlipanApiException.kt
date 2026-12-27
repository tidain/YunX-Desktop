package com.yunx.app.data.network

/**
 * 阿里云盘 API 业务异常：携带对用户友好的中文提示 [message] 与服务端错误码 [code]，
 * 用于把具体错误原因（如「提取码错误」「分享已取消」「分享已过期」「分享不存在」）透传给上层与 UI。
 */
class AlipanApiException(message: String, val code: String = "") : Exception(message)
