package com.yunx.app.data.network

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 阿里云盘设备会话签名器（secp256k1 ECDSA + 恢复位 + Lower-S）。
 *
 * 阿里云盘个人盘接口（`file/list`、`get_download_url`、`v3/batch` 等）校验请求头：
 * - `X-Device-Id`：由 `userId` 派生的 64 位小写 hex 设备标识；
 * - `X-Signature`：用该设备私钥对 `SHA256("$appId:$deviceId:$userId:$nonce")` 的 65 字节签名
 *   （`r(32) || s(32) || recId(1)` 小写 hex，s 规范化至曲线半阶以下）。
 * 当服务端返回 `DeviceSessionSignatureInvalid` 时，携带同一公钥 `pubKey`（非压缩 `04 || x || y`）
 * 调用 `users/v1/users/device/create_session` 注册会话即可放行。
 *
 * 纯 JDK `BigInteger` 实现，零外部密码学依赖。
 */
object AlipanDeviceSigner {

    internal val P = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16)
    internal val N = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16)
    private val HALF_N = N.shiftRight(1)
    private val THREE = BigInteger.valueOf(3)
    private val TWO = BigInteger.valueOf(2)
    internal val GX = BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798", 16)
    internal val GY = BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8", 16)

    internal data class Point(val x: BigInteger?, val y: BigInteger?) {
        val isInfinity: Boolean get() = x == null || y == null
    }

    private val INFINITY = Point(null, null)
    private val G = Point(GX, GY)
    private val random = SecureRandom()

    data class DeviceSession(
        val userId: String,
        val deviceId: String,
        val publicKeyHex: String,
        val signatureHex: String,
        val nonce: Int = 0
    )

    /** 按 `userId` 确定性派生设备 ID、secp256k1 密钥对与会话签名。 */
    fun buildSession(userId: String, nonce: Int = 0): DeviceSession {
        val uid = userId.trim()
        val seedBytes = sha256(uid.toByteArray(Charsets.UTF_8))
        val deviceId = toHex(seedBytes)
        val privKey = BigInteger(1, seedBytes).mod(N.subtract(BigInteger.ONE)).add(BigInteger.ONE)
        val pubPoint = scalarMul(privKey, G)
        val pubKeyHex = "04" + toFixedHex(pubPoint.x!!, 32) + toFixedHex(pubPoint.y!!, 32)
        val message = "${AlipanConstants.SECP_APP_ID}:$deviceId:$uid:$nonce"
        val digest = sha256(message.toByteArray(Charsets.UTF_8))
        val signatureHex = signRecoverable(privKey, digest)
        return DeviceSession(
            userId = uid,
            deviceId = deviceId,
            publicKeyHex = pubKeyHex,
            signatureHex = signatureHex,
            nonce = nonce
        )
    }

    /** 对 32 字节消息摘要生成 65 字节（130 位 hex）可恢复 Lower-S 签名。 */
    internal fun signRecoverable(privateKey: BigInteger, hash32: ByteArray): String {
        val z = BigInteger(1, hash32)
        while (true) {
            val kBytes = ByteArray(32)
            random.nextBytes(kBytes)
            val k = BigInteger(1, kBytes).mod(N.subtract(BigInteger.ONE)).add(BigInteger.ONE)
            val rPoint = scalarMul(k, G)
            val rx = rPoint.x ?: continue
            val ry = rPoint.y ?: continue
            val r = rx.mod(N)
            if (r.signum() == 0) continue
            var s = k.modInverse(N).multiply(z.add(r.multiply(privateKey))).mod(N)
            if (s.signum() == 0) continue
            var recId = (if (ry.testBit(0)) 1 else 0) or (if (rx >= N) 2 else 0)
            if (s > HALF_N) {
                s = N.subtract(s)
                recId = recId xor 1
            }
            return toFixedHex(r, 32) + toFixedHex(s, 32) + "%02x".format(recId and 0xFF)
        }
    }

    /** 校验签名有效性（供单元测试验证曲线算术与签名正确性）。 */
    internal fun verify(publicKeyHex: String, hash32: ByteArray, signatureHex: String): Boolean {
        if (publicKeyHex.length != 130 || !publicKeyHex.startsWith("04")) return false
        if (signatureHex.length != 130) return false
        val qx = BigInteger(publicKeyHex.substring(2, 66), 16)
        val qy = BigInteger(publicKeyHex.substring(66, 130), 16)
        val q = Point(qx, qy)
        if (!isOnCurve(q)) return false
        val r = BigInteger(signatureHex.substring(0, 64), 16)
        val s = BigInteger(signatureHex.substring(64, 128), 16)
        if (r.signum() <= 0 || r >= N || s.signum() <= 0 || s >= N) return false
        val z = BigInteger(1, hash32)
        val w = s.modInverse(N)
        val u1 = z.multiply(w).mod(N)
        val u2 = r.multiply(w).mod(N)
        val p = pointAdd(scalarMul(u1, G), scalarMul(u2, q))
        if (p.isInfinity) return false
        return p.x!!.mod(N) == r
    }

    internal fun isOnCurve(pt: Point): Boolean {
        if (pt.isInfinity) return false
        val lhs = pt.y!!.multiply(pt.y).mod(P)
        val rhs = pt.x!!.modPow(THREE, P).add(BigInteger.valueOf(7)).mod(P)
        return lhs == rhs
    }

    internal fun scalarMul(k: BigInteger, point: Point): Point {
        var result = INFINITY
        var addend = point
        var scalar = k
        while (scalar.signum() > 0) {
            if (scalar.testBit(0)) {
                result = pointAdd(result, addend)
            }
            addend = pointDouble(addend)
            scalar = scalar.shiftRight(1)
        }
        return result
    }

    private fun pointDouble(pt: Point): Point {
        if (pt.isInfinity || pt.y!!.signum() == 0) return INFINITY
        val x = pt.x!!
        val y = pt.y
        val lambda = THREE.multiply(x).multiply(x).multiply(TWO.multiply(y).modInverse(P)).mod(P)
        val xr = lambda.multiply(lambda).subtract(TWO.multiply(x)).mod(P)
        val yr = lambda.multiply(x.subtract(xr)).subtract(y).mod(P)
        return Point(xr, yr)
    }

    private fun pointAdd(p1: Point, p2: Point): Point {
        if (p1.isInfinity) return p2
        if (p2.isInfinity) return p1
        val x1 = p1.x!!
        val y1 = p1.y!!
        val x2 = p2.x!!
        val y2 = p2.y!!
        if (x1 == x2) {
            return if (y1 == y2) pointDouble(p1) else INFINITY
        }
        val lambda = y2.subtract(y1).multiply(x2.subtract(x1).mod(P).modInverse(P)).mod(P)
        val xr = lambda.multiply(lambda).subtract(x1).subtract(x2).mod(P)
        val yr = lambda.multiply(x1.subtract(xr)).subtract(y1).mod(P)
        return Point(xr, yr)
    }

    internal fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun toFixedHex(value: BigInteger, byteLen: Int): String {
        val raw = value.toString(16).lowercase()
        val target = byteLen * 2
        return if (raw.length >= target) raw.takeLast(target) else raw.padStart(target, '0')
    }
}
