package io.clashtier.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCryptoTest {

    private val sample = """{"format":"clashtier-settings","version":1,"clash":{"profiles":[{"id":"a","name":"配置A"}]},"apps":{"bypassPackages":["com.example.a"]},"note":"中文/多行\n测试"}"""
    private val password = "s3cret-同步密码!"

    @Test
    fun roundTripRestoresPlaintext() {
        val env = SyncCrypto.encrypt(sample, password)
        assertTrue(env.contains("\"format\": \"${SyncCrypto.FORMAT}\""))
        assertFalse(env.contains("配置A"))
        assertFalse(env.contains("com.example.a"))
        assertFalse(env.contains(password))
        assertEquals(sample, SyncCrypto.decrypt(env, password))
    }

    @Test
    fun encryptUsesFreshSaltAndIv() {
        val a = SyncCrypto.encrypt(sample, password)
        val b = SyncCrypto.encrypt(sample, password)
        assertNotEquals(a, b)
        assertEquals(sample, SyncCrypto.decrypt(a, password))
        assertEquals(sample, SyncCrypto.decrypt(b, password))
    }

    @Test
    fun wrongPasswordFailsWithClearMessage() {
        val env = SyncCrypto.encrypt(sample, password)
        val ex = assertThrows(IllegalArgumentException::class.java) {
            SyncCrypto.decrypt(env, "wrong-password")
        }
        assertTrue(ex.message.orEmpty().contains("解密失败"))
    }

    @Test
    fun tamperedCiphertextAndHeaderFail() {
        val env = SyncCrypto.encrypt(sample, password)
        // 篡改密文：把 data 行 base64 的第一个字符换掉（保持合法 base64）
        val dataLine = env.lines().first { it.trimStart().startsWith("\"data\":") }
        val oldVal = dataLine.substringAfter("\"data\": \"").substringBefore("\"")
        val flipped = (if (oldVal[0] == 'A') 'B' else 'A') + oldVal.substring(1)
        val tampered = env.replace(oldVal, flipped)
        assertThrows(IllegalArgumentException::class.java) { SyncCrypto.decrypt(tampered, password) }

        // 篡改迭代次数：密钥派生结果不同，解密失败
        val tamperedIter = env.replace("\"iterations\": ${SyncCrypto.ITERATIONS}", "\"iterations\": 1000")
        assertThrows(IllegalArgumentException::class.java) { SyncCrypto.decrypt(tamperedIter, password) }
    }

    @Test
    fun blankPasswordRejected() {
        assertThrows(IllegalArgumentException::class.java) { SyncCrypto.encrypt(sample, "  ") }
        val env = SyncCrypto.encrypt(sample, password)
        assertThrows(IllegalArgumentException::class.java) { SyncCrypto.decrypt(env, "") }
    }

    @Test
    fun invalidEnvelopesRejected() {
        val bad = listOf(
            "",
            "not-json",
            "{}",
            "{\"format\":\"other\",\"version\":1}",
            "{\"format\":\"${SyncCrypto.FORMAT}\",\"version\":99}",
            "{\"format\":\"${SyncCrypto.FORMAT}\",\"version\":1,\"kdf\":\"${SyncCrypto.KDF}\",\"cipher\":\"${SyncCrypto.CIPHER}\",\"iterations\":120000}",
            "{\"format\":\"${SyncCrypto.FORMAT}\",\"version\":1,\"kdf\":\"${SyncCrypto.KDF}\",\"cipher\":\"${SyncCrypto.CIPHER}\",\"iterations\":120000,\"salt\":\"!!!\",\"iv\":\"AAAA\",\"data\":\"AAAA\"}",
        )
        for (text in bad) {
            assertThrows("should reject: $text", IllegalArgumentException::class.java) {
                SyncCrypto.decrypt(text, password)
            }
        }
    }
}
