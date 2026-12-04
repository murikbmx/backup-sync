package io.github.murikbmx.backupsync.core

import java.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class WrongPasswordException : Exception(t("wrong_password"))

/**
 * Files encrypted with AES-256-GCM, the key derived from the password with PBKDF2.
 * The salt and a check value live in the repo in [META_FILE], so a new phone needs only the password.
 * Encrypted file: "BSY1" + 12-byte IV + ciphertext with the GCM tag.
 */
object Crypto {
    const val META_FILE = ".backupsync.json"
    const val SUFFIX = ".enc"
    /** Bytes an encrypted file has on top of the plain one: magic, IV and GCM tag */
    const val OVERHEAD = 4 + 12 + 16
    private val MAGIC = "BSY1".toByteArray()
    private const val ITERATIONS = 310_000
    private const val CHECK = "backupsync-ok"
    private val random = SecureRandom()

    class Key(val spec: SecretKeySpec, val meta: JSONObject)

    private var cached: Triple<String, String, Key>? = null

    private fun derive(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val raw = f.generateSecret(PBEKeySpec(password.toCharArray(), salt, iterations, 256)).encoded
        return SecretKeySpec(raw, "AES")
    }

    /** A new key with a new salt, for a repo without encrypted files yet */
    fun newKey(password: String): Key {
        val salt = ByteArray(16).also(random::nextBytes)
        val spec = derive(password, salt, ITERATIONS)
        val meta = JSONObject()
            .put("version", 1)
            .put("kdf", "PBKDF2WithHmacSHA256")
            .put("iterations", ITERATIONS)
            .put("salt", Base64.getEncoder().encodeToString(salt))
            .put("check", Base64.getEncoder().encodeToString(encrypt(CHECK.toByteArray(), spec)))
        return Key(spec, meta)
    }

    /** The key of an existing repo; throws [WrongPasswordException] if the password does not fit */
    fun key(password: String, metaText: String): Key {
        cached?.let { (p, m, k) -> if (p == password && m == metaText) return k }
        val meta = JSONObject(metaText)
        val salt = Base64.getMimeDecoder().decode(meta.getString("salt"))
        val spec = derive(password, salt, meta.optInt("iterations", ITERATIONS))
        val check = decrypt(Base64.getMimeDecoder().decode(meta.getString("check")), spec)
        if (!check.contentEquals(CHECK.toByteArray())) throw WrongPasswordException()
        return Key(spec, meta).also { cached = Triple(password, metaText, it) }
    }

    fun encrypt(plain: ByteArray, key: SecretKeySpec): ByteArray {
        val iv = ByteArray(12).also(random::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return MAGIC + iv + c.doFinal(plain)
    }

    fun decrypt(data: ByteArray, key: SecretKeySpec): ByteArray {
        if (data.size < MAGIC.size + 12 + 16 || !data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw IllegalArgumentException(t("not_encrypted"))
        }
        val iv = data.copyOfRange(MAGIC.size, MAGIC.size + 12)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        return try {
            c.doFinal(data, MAGIC.size + 12, data.size - MAGIC.size - 12)
        } catch (e: AEADBadTagException) {
            throw WrongPasswordException()
        }
    }
}
