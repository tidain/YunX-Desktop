package com.yunx.app.data.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/** 阿里云盘 secp256k1 设备会话签名器单元测试。 */
class AlipanDeviceSignerTest {

    @Test
    fun buildsDeterministicDeviceIdAndVerifiableRecoverableSignature() {
        val s1 = AlipanDeviceSigner.buildSession("user_123456", nonce = 0)
        val s2 = AlipanDeviceSigner.buildSession("user_123456", nonce = 0)

        assertEquals(64, s1.deviceId.length)
        assertEquals(s1.deviceId, s2.deviceId)
        assertEquals(130, s1.publicKeyHex.length)
        assertTrue(s1.publicKeyHex.startsWith("04"))
        assertEquals(s1.publicKeyHex, s2.publicKeyHex)
        assertEquals(130, s1.signatureHex.length)

        // 验证 recovery id 在合法范围 (00..03) 且 S <= N/2 (Lower-S)
        val recId = s1.signatureHex.substring(128, 130).toInt(16)
        assertTrue(recId in 0..3)
        val sVal = BigInteger(s1.signatureHex.substring(64, 128), 16)
        assertTrue(sVal <= AlipanDeviceSigner.N.shiftRight(1))

        // 验证 ECDSA 签名对原始摘要验签通过
        val msg = "${AlipanConstants.SECP_APP_ID}:${s1.deviceId}:user_123456:0"
        val digest = AlipanDeviceSigner.sha256(msg.toByteArray(Charsets.UTF_8))
        assertTrue(AlipanDeviceSigner.verify(s1.publicKeyHex, digest, s1.signatureHex))
    }
}
