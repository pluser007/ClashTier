package io.clashtier.app.data

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * WebDAV 云同步的数据加密（1.0.4）。
 *
 * 同步内容与「导出设置」完全相同（JSON 文本），上传前用用户设定的同步密码加密：
 *  - 密钥派生：PBKDF2-HMAC-SHA256，随机 16 字节 salt，默认 120,000 次迭代（迭代次数随文件头保存，便于以后调整）；
 *  - 加密：AES-256-GCM，随机 12 字节 IV，128 位认证标签；文件头字段作为 AAD 绑定，篡改即解密失败；
 *  - 落盘/上传的是 JSON 信封，只有 base64 的 salt/iv/密文，不含任何明文设置或密码。
 *
 * 纯函数 + 标准 JCE 算法，可在 JVM 单测直接运行。
 */
object SyncCrypto {
    const val FORMAT = "clashtier-sync"
    const val FORMAT_VERSION = 1
    const val KDF = "PBKDF2WithHmacSHA256"
    const val CIPHER = "AES/GCM/NoPadding"
    const val ITERATIONS = 120_000
    const val MIN_ITERATIONS = 1_000
    const val MAX_ITERATIONS = 5_000_000
    const val MAX_ENVELOPE_BYTES = 4 * 1024 * 1024

    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val MIN_SALT_BYTES = 8
    private const val MAX_SALT_BYTES = 64

    /** 加密设置文本，返回可直接上传/保存的 JSON 信封 */
    fun encrypt(plaintext: String, password: String, random: SecureRandom = SecureRandom()): String {
        if (password.isBlank()) throw IllegalArgumentException("同步密码不能为空")
        val plain = plaintext.toByteArray(Charsets.UTF_8)
        if (plain.size > MAX_ENVELOPE_BYTES) throw IllegalArgumentException("待同步的设置过大（上限 4 MB）")
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(deriveKey(password, salt, ITERATIONS), "AES"),
            GCMParameterSpec(TAG_BITS, iv),
        )
        cipher.updateAAD(aad(ITERATIONS))
        val data = cipher.doFinal(plain)
        val b64 = Base64.getEncoder()
        return buildString(data.size * 2 + 256) {
            append("{\n")
            append("  \"format\": \"").append(FORMAT).append("\",\n")
            append("  \"version\": ").append(FORMAT_VERSION).append(",\n")
            append("  \"kdf\": \"").append(KDF).append("\",\n")
            append("  \"cipher\": \"").append(CIPHER).append("\",\n")
            append("  \"iterations\": ").append(ITERATIONS).append(",\n")
            append("  \"salt\": \"").append(b64.encodeToString(salt)).append("\",\n")
            append("  \"iv\": \"").append(b64.encodeToString(iv)).append("\",\n")
            append("  \"data\": \"").append(b64.encodeToString(data)).append("\"\n")
            append("}\n")
        }
    }

    /** 解密信封，返回原始设置文本；密码错误/数据损坏/格式不对都抛出带中文说明的异常 */
    fun decrypt(envelope: String, password: String): String {
        if (password.isBlank()) throw IllegalArgumentException("同步密码不能为空")
        if (envelope.isBlank()) throw IllegalArgumentException("同步文件为空")
        if (envelope.length > MAX_ENVELOPE_BYTES) throw IllegalArgumentException("同步文件过大（上限 4 MB）")
        val root = parseEnvelope(envelope)
        val fmt = root["format"]?.toString()?.trim()
        if (fmt != FORMAT) throw IllegalArgumentException("不是 ClashTier 同步文件（缺少 format=$FORMAT）")
        val ver = intOf(root["version"]) ?: throw IllegalArgumentException("同步文件缺少版本号")
        if (ver > FORMAT_VERSION) throw IllegalArgumentException("同步文件版本过新（v$ver），请升级 App")
        if (ver < 1) throw IllegalArgumentException("同步文件版本无效（v$ver）")
        val kdf = root["kdf"]?.toString()?.trim()
        if (kdf != KDF) throw IllegalArgumentException("不支持的密钥派生算法：${kdf ?: "（空）"}")
        val cipherName = root["cipher"]?.toString()?.trim()
        if (cipherName != CIPHER) throw IllegalArgumentException("不支持的加密算法：${cipherName ?: "（空）"}")
        val iterations = intOf(root["iterations"]) ?: throw IllegalArgumentException("同步文件缺少迭代次数")
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw IllegalArgumentException("同步文件迭代次数无效（$iterations）")
        }
        val dec = Base64.getDecoder()
        val salt = decodeB64(dec, root["salt"]?.toString(), "salt")
        if (salt.size !in MIN_SALT_BYTES..MAX_SALT_BYTES) throw IllegalArgumentException("同步文件 salt 长度无效")
        val iv = decodeB64(dec, root["iv"]?.toString(), "iv")
        if (iv.size != IV_BYTES) throw IllegalArgumentException("同步文件 iv 长度无效")
        val data = decodeB64(dec, root["data"]?.toString(), "data")
        if (data.size <= TAG_BITS / 8) throw IllegalArgumentException("同步文件密文长度无效")

        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(deriveKey(password, salt, iterations), "AES"),
            GCMParameterSpec(TAG_BITS, iv),
        )
        cipher.updateAAD(aad(iterations))
        val plain = try {
            cipher.doFinal(data)
        } catch (e: AEADBadTagException) {
            throw IllegalArgumentException("解密失败：同步密码错误，或云端同步文件已损坏")
        } catch (e: Exception) {
            throw IllegalArgumentException("解密失败：${e.message ?: e.javaClass.simpleName}")
        }
        return String(plain, Charsets.UTF_8)
    }

    // ---------------------------------------------------------------- helpers

    private fun aad(iterations: Int): ByteArray =
        "$FORMAT|$FORMAT_VERSION|$KDF|$CIPHER|$iterations".toByteArray(Charsets.UTF_8)

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance(KDF).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun parseEnvelope(text: String): Map<*, *> {
        val loader = LoaderOptions().apply {
            isAllowDuplicateKeys = true
            codePointLimit = MAX_ENVELOPE_BYTES
            maxAliasesForCollections = 16
        }
        val loaded = runCatching { Yaml(SafeConstructor(loader)).load<Any?>(text) }
            .getOrElse { throw IllegalArgumentException("解析同步文件失败：${it.message ?: "格式错误"}") }
            ?: throw IllegalArgumentException("同步文件为空")
        return loaded as? Map<*, *> ?: throw IllegalArgumentException("同步文件格式错误（顶层应为 JSON 对象）")
    }

    private fun intOf(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun decodeB64(decoder: Base64.Decoder, raw: String?, name: String): ByteArray {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) throw IllegalArgumentException("同步文件缺少 $name 字段")
        return try {
            decoder.decode(s)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("同步文件 $name 字段不是有效的 Base64")
        }
    }
}
