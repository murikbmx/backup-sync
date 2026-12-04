package io.github.murikbmx.backupsync.core

import java.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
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
 * Encrypted file, current format: "BSY2" + 8 random bytes, then the file in chunks of [CHUNK] bytes,
 * each sealed on its own with AES-GCM (IV: the 8 random bytes + the chunk number; the last chunk is marked,
 * so a cut file does not pass). Works as a stream: a file of any size, little memory.
 * First versions: "BSY1" + 12-byte IV + the whole file as one GCM ciphertext (still read; the check value too).
 */
object Crypto {
    const val META_FILE = ".backupsync.json"
    const val SUFFIX = ".enc"
    /** Plain bytes per chunk of the "BSY2" format */
    const val CHUNK = 1 shl 20
    private const val HEADER = 4 + 8
    private val MAGIC = "BSY1".toByteArray()
    private val MAGIC2 = "BSY2".toByteArray()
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

    /** Size of a file of [plain] bytes once encrypted (current format) */
    fun encryptedSize(plain: Long): Long {
        val chunks = if (plain == 0L) 1 else (plain + CHUNK - 1) / CHUNK
        return HEADER + plain + 16 * chunks
    }

    /** Plain size of an encrypted file of [stored] bytes (exact for the current format, close for the first one) */
    fun plainSize(stored: Long): Long {
        if (stored < HEADER + 16) return 0
        val chunks = maxOf(1, (stored - HEADER + CHUNK + 16 - 1) / (CHUNK + 16))
        return maxOf(0, stored - HEADER - 16 * chunks)
    }

    private fun chunkCipher(mode: Int, key: SecretKeySpec, prefix: ByteArray, index: Long, last: Boolean): Cipher {
        val iv = ByteArray(12)
        prefix.copyInto(iv)
        for (i in 0 until 4) iv[8 + i] = (index ushr (24 - 8 * i)).toByte()
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(byteArrayOf(if (last) 1 else 0))
        }
    }

    /** Reads up to [len] bytes into [buf]; fewer only at the end of [input] */
    internal fun readFully(input: InputStream, buf: ByteArray, len: Int): Int {
        var n = 0
        while (n < len) {
            val r = input.read(buf, n, len - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    /** The encrypted form of [plain], read as it goes; [plain] must hold exactly [size] bytes */
    class Encrypting(private val plain: InputStream, private val size: Long, private val key: SecretKeySpec) : InputStream() {
        private val prefix = ByteArray(8).also(random::nextBytes)
        private var index = 0L
        private var left = size
        private var started = false
        private var finished = false
        private var out = ByteArray(0)
        private var pos = 0
        private val buf = ByteArray(CHUNK)

        private fun refill(): Boolean {
            if (finished) return false
            val len = minOf(left, CHUNK.toLong()).toInt()
            if (readFully(plain, buf, len) < len) throw IOException(t("file_changed"))
            left -= len
            val last = left == 0L
            val sealed = chunkCipher(Cipher.ENCRYPT_MODE, key, prefix, index++, last).doFinal(buf, 0, len)
            out = if (started) sealed else MAGIC2 + prefix + sealed
            started = true
            finished = last
            pos = 0
            return true
        }

        override fun read(): Int {
            while (pos >= out.size) if (!refill()) return -1
            return out[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= out.size) if (!refill()) return -1
            val n = minOf(len, out.size - pos)
            out.copyInto(b, off, pos, pos + n)
            pos += n
            return n
        }

        override fun close() = plain.close()
    }

    /**
     * Takes an encrypted file (either format) and writes the plain one to [plain]; [close] checks the end.
     * Throws [WrongPasswordException] if a chunk does not open with the key.
     */
    class Decrypting(private val plain: OutputStream, private val key: SecretKeySpec) : OutputStream() {
        private val header = ByteArray(HEADER)
        private var headerFill = 0
        private var legacy: ByteArrayOutputStream? = null
        private val buf = ByteArray(CHUNK + 16)
        private var fill = 0
        private var index = 0L
        private var closed = false

        private fun open(len: Int, last: Boolean) {
            val c = chunkCipher(Cipher.DECRYPT_MODE, key, header.copyOfRange(4, HEADER), index++, last)
            val out = try {
                c.doFinal(buf, 0, len)
            } catch (e: AEADBadTagException) {
                throw WrongPasswordException()
            }
            plain.write(out)
        }

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var l = len
            while (headerFill < HEADER && l > 0) {
                header[headerFill++] = b[o++]
                l--
                if (headerFill == HEADER) {
                    val magic = header.copyOfRange(0, 4)
                    when {
                        magic.contentEquals(MAGIC2) -> {}
                        magic.contentEquals(MAGIC) -> legacy = ByteArrayOutputStream().apply { write(header) }
                        else -> throw IllegalArgumentException(t("not_encrypted"))
                    }
                }
            }
            if (l == 0) return
            legacy?.let { it.write(b, o, l); return }
            while (l > 0) {
                if (fill == buf.size) { // a full chunk and more after it: not the last one
                    open(fill, last = false)
                    fill = 0
                }
                val n = minOf(l, buf.size - fill)
                b.copyInto(buf, fill, o, o + n)
                fill += n
                o += n
                l -= n
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                val old = legacy
                when {
                    old != null -> plain.write(decrypt(old.toByteArray(), key))
                    headerFill < HEADER || fill < 16 -> throw IllegalArgumentException(t("not_encrypted"))
                    else -> open(fill, last = true)
                }
            } finally {
                plain.close()
            }
        }
    }
}
