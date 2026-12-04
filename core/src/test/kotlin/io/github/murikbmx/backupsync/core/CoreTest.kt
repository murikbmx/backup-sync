package io.github.murikbmx.backupsync.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CoreTest {
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private val sizes = listOf(0, 1, 15, 16, 1000, Crypto.CHUNK - 1, Crypto.CHUNK, Crypto.CHUNK + 1, 3 * Crypto.CHUNK + 777)

    private fun data(n: Int) = ByteArray(n).also { Random(n.toLong()).nextBytes(it) }

    private fun encrypt(plain: ByteArray) = Crypto.Encrypting(plain.inputStream(), plain.size.toLong(), key).readBytes()

    /** Feeds [enc] to the decrypter in uneven pieces, as a download would */
    private fun decrypt(enc: ByteArray, k: SecretKeySpec = key): ByteArray {
        val out = ByteArrayOutputStream()
        Crypto.Decrypting(out, k).use { d ->
            var pos = 0
            var step = 1
            while (pos < enc.size) {
                val n = minOf(step, enc.size - pos)
                d.write(enc, pos, n)
                pos += n
                step = step * 3 + 7
            }
        }
        return out.toByteArray()
    }

    @Test
    fun streamRoundTrip() {
        for (n in sizes) {
            val plain = data(n)
            val enc = encrypt(plain)
            assertEquals(Crypto.encryptedSize(n.toLong()), enc.size.toLong(), "size of $n")
            assertEquals(n.toLong(), Crypto.plainSize(enc.size.toLong()), "plain size of $n")
            assertContentEquals(plain, decrypt(enc), "round trip of $n")
        }
    }

    @Test
    fun firstFormatStillReads() {
        val plain = data(5000)
        assertContentEquals(plain, decrypt(Crypto.encrypt(plain, key)))
    }

    @Test
    fun cutOrWrongKeyFails() {
        val enc = encrypt(data(2 * Crypto.CHUNK + 5))
        // cut at a chunk end: without the mark of the last chunk it must not pass
        val cut = enc.copyOfRange(0, 12 + Crypto.CHUNK + 16)
        assertFailsWith<WrongPasswordException> { decrypt(cut) }
        val other = SecretKeySpec(ByteArray(32) { 7 }, "AES")
        assertFailsWith<WrongPasswordException> { decrypt(enc, other) }
    }

    @Test
    fun shortSourceFails() {
        assertFailsWith<java.io.IOException> {
            Crypto.Encrypting(ByteArray(10).inputStream(), 20, key).readBytes()
        }
    }

    /** The whole-file MAC of the first versions, known to match MEGA */
    private fun referenceMac(data: ByteArray, key: ByteArray, nonce: ByteArray): ByteArray {
        val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
        val fileMac = ByteArray(16)
        var pos = 0
        var chunk = 1
        fun mix(mac: ByteArray, block: ByteArray, off: Int, len: Int) {
            for (i in 0 until 16) mac[i] = (mac[i].toInt() xor (if (i < len) block[off + i].toInt() else 0)).toByte()
            ecb.doFinal(mac, 0, 16, mac, 0)
        }
        while (pos < data.size) {
            val size = minOf(chunk.coerceAtMost(8) * 131072, data.size - pos)
            val mac = nonce + nonce
            var i = 0
            while (i < size) {
                mix(mac, data, pos + i, minOf(16, size - i))
                i += 16
            }
            mix(fileMac, mac, 0, 16)
            pos += size
            chunk++
        }
        val out = ByteArray(8)
        for (j in 0 until 4) {
            out[j] = (fileMac[j].toInt() xor fileMac[j + 4].toInt()).toByte()
            out[j + 4] = (fileMac[j + 8].toInt() xor fileMac[j + 12].toInt()).toByte()
        }
        return out
    }

    @Test
    fun megaMacMatchesTheFirstOne() {
        val k = ByteArray(16) { (it * 5).toByte() }
        val nonce = ByteArray(8) { (it + 1).toByte() }
        for (n in listOf(0, 5, 16, 131072, 131073, 4718592, 4718592 + 3, 7 * 1048576 + 333)) {
            val d = data(n)
            val mac = Mega.MetaMac(k, nonce)
            var pos = 0
            var step = 1000
            while (pos < n) {
                val len = minOf(step, n - pos)
                mac.update(d, pos, len)
                pos += len
                step = step * 2 + 13
            }
            assertContentEquals(referenceMac(d, k, nonce), mac.finish(), "mac of $n")
        }
    }

    /** A storage in memory */
    private class MemoryStorage : Storage {
        val files = HashMap<String, ByteArray>()
        override val stateName = "state-test"
        override val maxFile = Long.MAX_VALUE
        override fun list() = files.mapValues { (p, b) -> Storage.Remote(p, GitHub.blobSha(b), b.size.toLong()) }
        override fun read(file: Storage.Remote, out: OutputStream) = out.write(files.getValue(file.id))
        override fun begin() = object : Storage.Batch {
            override fun put(path: String, size: Long, data: InputStream): String {
                val b = data.use { it.readBytes() }
                assertEquals(size, b.size.toLong(), "declared size of $path")
                files[path] = b
                return GitHub.blobSha(b)
            }
            override fun delete(path: String) { files.remove(path) }
            override fun move(from: String, to: String, file: Storage.Remote) { files[to] = files.remove(from)!! }
            override fun commit(message: String) {}
        }
    }

    private fun tempDir(): File = Files.createTempDirectory("bs").toFile().also { it.deleteOnExit() }

    @Test
    fun uploadThenFetchOnAnotherDevice() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
            linux.prepare()
            val big = data(2 * Crypto.CHUNK + 99)
            File(linux.dir, "sub").mkdirs()
            File(linux.dir, "sub/big.bin").writeBytes(big)
            File(linux.dir, "a.txt").writeText("hello")
            assertEquals(2, linux.upload(storage, password, "test"))
            assertEquals(0, linux.upload(storage, password, "test"), "nothing new")

            val windowsRoot = tempDir()
            val windows = SyncEngine(windowsRoot, "Windows", tempDir()) {}
            windows.prepare()
            windows.refresh(storage, password)
            val ph = File(windowsRoot, "Linux/sub/big.bin.cloud")
            assertTrue(windows.isPlaceholder(ph), "placeholder")
            assertEquals(big.size.toLong(), windows.info(storage, "Linux/sub/big.bin")!!.size)
            val got = windows.fetch(storage, password, "Linux/sub/big.bin")
            assertContentEquals(big, got.readBytes())
            assertTrue(!ph.exists())
        }
    }

    @Test
    fun emptyFoldersAndFolderDelete() {
        val storage = MemoryStorage()
        val linuxRoot = tempDir()
        val linux = SyncEngine(linuxRoot, "Linux", tempDir()) {}
        linux.prepare()
        File(linux.dir, "Empty/Inner").mkdirs()
        File(linux.dir, "Docs").mkdirs()
        File(linux.dir, "Docs/a.txt").writeText("a")
        File(linux.dir, "Docs/b.txt").writeText("b")
        assertEquals(3, linux.upload(storage, "", "test"))
        assertTrue("Linux/Empty/Inner/${SyncEngine.KEEP}" in storage.files)

        val windowsRoot = tempDir()
        val windows = SyncEngine(windowsRoot, "Windows", tempDir()) {}
        windows.prepare()
        windows.refresh(storage, "")
        assertTrue(File(windowsRoot, "Linux/Empty/Inner").isDirectory, "empty folder shown")
        assertTrue(File(windowsRoot, "Linux/Docs/a.txt.cloud").isFile)
        assertEquals(2, windows.folderInfo(storage, "Linux/Docs").files)
        assertEquals(2, windows.fetchFolder(storage, "", "Linux/Docs"))
        assertEquals("b", File(windowsRoot, "Linux/Docs/b.txt").readText())
        assertEquals(2 to 0, windows.freeUpFolder(storage, "Linux/Docs"))
        assertTrue(File(windowsRoot, "Linux/Docs/b.txt.cloud").isFile)

        // deleted from the Windows side: gone from the storage, and from Linux at its next check
        windows.deleteFolder(storage, "Linux/Docs", "test")
        assertTrue(storage.files.keys.none { it.startsWith("Linux/Docs/") })
        assertTrue(!File(windowsRoot, "Linux/Docs").exists())
        linux.refresh(storage, "")
        assertTrue(!File(linux.dir, "Docs").exists(), "deleted on the other device")
        assertEquals(0, linux.upload(storage, "", "test"), "does not come back")
        assertTrue(File(linux.dir, "Empty/Inner").isDirectory, "the rest stays")
    }

    @Test
    fun changedHereComesBackAndLostStorageDeletesNothing() {
        val storage = MemoryStorage()
        val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
        linux.prepare()
        File(linux.dir, "a.txt").writeText("a")
        File(linux.dir, "b.txt").writeText("b")
        linux.upload(storage, "secret", "test")
        // a.txt deleted elsewhere but edited here meanwhile: it goes up again
        storage.files.remove("Linux/a.txt.enc")
        File(linux.dir, "a.txt").writeText("a, edited")
        File(linux.dir, "a.txt").setLastModified(System.currentTimeMillis() + 5000)
        assertEquals(1, linux.upload(storage, "secret", "test"))
        assertTrue(File(linux.dir, "a.txt").isFile)
        // the whole backup gone (only the key file left): nothing is deleted here
        storage.files.keys.removeAll { it.startsWith("Linux/") }
        linux.refresh(storage, "secret")
        assertTrue(File(linux.dir, "a.txt").isFile && File(linux.dir, "b.txt").isFile)
    }

    @Test
    fun moveRenameAndNewFolder() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
            linux.prepare()
            File(linux.dir, "Docs").mkdirs()
            File(linux.dir, "Docs/a.txt").writeText("a")
            linux.upload(storage, password, "test")
            linux.move(storage, "Linux/Docs", "Linux/Papers", "test")
            assertTrue(File(linux.dir, "Papers/a.txt").isFile && !File(linux.dir, "Docs").exists())
            assertEquals(0, linux.upload(storage, password, "test"), "nothing to send again")
            linux.refresh(storage, password)
            assertTrue(File(linux.dir, "Papers/a.txt").isFile, "not taken for deleted")
            linux.move(storage, "Linux/Papers/a.txt", "Linux/Papers/b.txt", "test")
            assertTrue("Linux/Papers/b.txt" in linux.index(storage).files)
            linux.createFolder(storage, "Windows/New", "test")
            assertTrue("Windows/New" in linux.index(storage).folders)
            assertFailsWith<java.io.IOException> { linux.createFolder(storage, "Windows/New", "test") }
        }
    }

    @Test
    fun editedCopyIsKept() {
        val storage = MemoryStorage()
        val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
        linux.prepare()
        File(linux.dir, "notes.txt").writeText("v1")
        linux.upload(storage, "", "test")
        val winRoot = tempDir()
        val windows = SyncEngine(winRoot, "Windows", tempDir()) {}
        windows.prepare()
        windows.refresh(storage, "")
        val copy = windows.fetch(storage, "", "Linux/notes.txt")
        copy.writeText("edited on windows")
        copy.setLastModified(System.currentTimeMillis() + 5000)
        windows.refresh(storage, "")
        assertEquals("edited on windows", copy.readText(), "an edit alone is left alone")
        File(linux.dir, "notes.txt").writeText("v2")
        File(linux.dir, "notes.txt").setLastModified(System.currentTimeMillis() + 9000)
        linux.upload(storage, "", "test")
        windows.refresh(storage, "")
        assertEquals("v2", copy.readText())
        val kept = File(winRoot, "Linux").listFiles()!!.filter { it.name.startsWith("notes (") }
        assertEquals(1, kept.size)
        assertEquals("edited on windows", kept[0].readText())
    }
}
