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
            val ph = File(windowsRoot, "sub/big.bin.cloud")
            assertTrue(windows.isPlaceholder(ph), "placeholder")
            assertTrue(File(windowsRoot, "a.txt.cloud").isFile, "top level too")
            assertEquals(big.size.toLong(), windows.info(storage, "sub/big.bin")!!.size)
            val got = windows.fetch(storage, password, "sub/big.bin")
            assertContentEquals(big, got.readBytes())
            assertTrue(!ph.exists())
            assertEquals(0, windows.upload(storage, password, "test"), "a fetched file does not go back up")
        }
    }

    @Test
    fun piecesComeInOrder() {
        for (n in listOf(0, 1, 1000, 1001, 25_333)) {
            val d = data(n)
            val out = ByteArrayOutputStream()
            Mega.inPieces(n.toLong(), 1000, 6, { from, buf, len, _ ->
                Thread.sleep((from / 1000 * 7) % 5) // later pieces may be ready first
                d.copyInto(buf, 0, from.toInt(), from.toInt() + len)
            }) { buf, len -> out.write(buf, 0, len) }
            assertContentEquals(d, out.toByteArray(), "pieces of $n")
        }
        val e = assertFailsWith<MegaException> {
            Mega.inPieces(10_000, 1000, 6, { from, _, _, _ -> if (from == 3000L) throw MegaException(-17, "quota") }) { _, _ -> }
        }
        assertEquals(-17, e.code)
    }

    /** A download does not wait for an upload going on, and that upload leaves the new file and its record alone */
    @Test
    fun fetchDuringUpload() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val other = SyncEngine(tempDir(), "Linux", tempDir()) {}
            File(other.dir, "want.txt").writeText("wanted")
            File(other.dir, "d").mkdirs()
            for (i in 1..9) File(other.dir, "d/$i.txt").writeText("file $i")
            other.upload(storage, password, "test")

            val here = SyncEngine(tempDir(), "Windows", tempDir()) {}
            here.refresh(storage, password)
            File(here.dir, "a.bin").writeBytes(data(5000))
            val started = java.util.concurrent.CountDownLatch(1)
            val goOn = java.util.concurrent.CountDownLatch(1)
            val slow = object : Storage by storage {
                override fun begin(): Storage.Batch {
                    val b = storage.begin()
                    return object : Storage.Batch by b {
                        override fun put(path: String, size: Long, data: InputStream): String {
                            started.countDown()
                            goOn.await()
                            return b.put(path, size, data)
                        }
                    }
                }
            }
            var sent = -1
            val up = Thread { sent = here.upload(slow, password, "test") }.apply { isDaemon = true; start() }
            started.await()
            val get = java.util.concurrent.CompletableFuture.supplyAsync {
                here.fetch(storage, password, "want.txt").readText() to here.fetchFolder(storage, password, "d")
            }
            assertEquals("wanted" to 9, get.get(20, java.util.concurrent.TimeUnit.SECONDS))
            goOn.countDown()
            up.join()
            assertEquals(1, sent)
            assertEquals(0, here.upload(storage, password, "test"), "fetched files are known, nothing goes back up")
            assertEquals(0, here.refresh(storage, password))
            assertEquals(11, here.localFiles().size, "no copies kept aside")
            for (i in 1..9) assertEquals("file $i", File(here.dir, "d/$i.txt").readText())
        }
    }

    @Test
    fun editedAnywhereGoesEverywhere() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
            val windowsRoot = tempDir()
            val windows = SyncEngine(windowsRoot, "Windows", tempDir()) {}
            File(linux.dir.apply { mkdirs() }, "notes.txt").writeText("v1")
            linux.upload(storage, password, "test")
            windows.refresh(storage, password)
            val there = windows.fetch(storage, password, "notes.txt")
            // edited on Windows: goes up, and Linux gets it
            there.writeText("v2 from windows")
            assertEquals(1, windows.upload(storage, password, "test"))
            linux.refresh(storage, password)
            assertEquals("v2 from windows", File(linux.dir, "notes.txt").readText())
            assertEquals(0, linux.upload(storage, password, "test"), "not sent back")
            // a new file made on Windows in its own folder reaches Linux as a placeholder
            File(windowsRoot, "Photos").mkdirs()
            File(windowsRoot, "Photos/p.jpg").writeText("jpg")
            windows.upload(storage, password, "test")
            linux.refresh(storage, password)
            assertTrue(File(linux.dir, "Photos/p.jpg.cloud").isFile)
            // a file not edited here is not put back over a newer one
            File(linux.dir, "notes.txt").writeText("v3 from linux")
            linux.upload(storage, password, "test")
            assertEquals(0, windows.upload(storage, password, "test"), "older one stays here until the refresh")
            windows.refresh(storage, password)
            assertEquals("v3 from linux", there.readText())
        }
    }

    @Test
    fun editedOnBothSidesKeepsBoth() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
            val windowsRoot = tempDir()
            val windows = SyncEngine(windowsRoot, "Windows", tempDir()) {}
            File(linux.dir.apply { mkdirs() }, "notes.txt").writeText("v1")
            linux.upload(storage, password, "test")
            windows.refresh(storage, password)
            val there = windows.fetch(storage, password, "notes.txt")
            File(linux.dir, "notes.txt").writeText("linux edit")
            linux.upload(storage, password, "test")
            there.writeText("windows edit")
            // Windows uploads before it saw the Linux edit: its version goes up beside, nothing is overwritten
            assertEquals(1, windows.upload(storage, password, "test"))
            val copies = windowsRoot.listFiles()!!.filter { it.name.startsWith("notes (") }
            assertEquals(1, copies.size)
            assertEquals("windows edit", copies[0].readText())
            linux.refresh(storage, password)
            assertEquals("linux edit", File(linux.dir, "notes.txt").readText())
            windows.refresh(storage, password)
            assertEquals("linux edit", there.readText())
        }
    }

    @Test
    fun oldSystemFoldersArePlainFolders() {
        val storage = MemoryStorage()
        storage.files["Android/contacts.vcf"] = "vcf".toByteArray()
        storage.files["Linux/Docs/a.txt"] = "a".toByteArray()
        val root = tempDir()
        File(root, "Windows").mkdirs() // left empty by an older version
        File(root, "Linux/Docs").mkdirs()
        File(root, "Linux/Docs/a.txt").writeText("a") // the same file as in the storage
        val pc = SyncEngine(root, "Linux", tempDir()) {}
        pc.refresh(storage, "")
        assertTrue(!File(root, "Windows").exists(), "empty old folder removed")
        assertTrue(File(root, "Android/contacts.vcf.cloud").isFile)
        assertEquals(0, pc.upload(storage, "", "test"), "same file is not sent again")
        pc.move(storage, "Android", "Phone", "test")
        assertTrue("Phone/contacts.vcf" in storage.files && storage.files.keys.none { it.startsWith("Android/") })
        pc.createFolder(storage, "Top", "test")
        assertTrue("Top" in pc.index(storage).folders)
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
        assertTrue("Empty/Inner/${SyncEngine.KEEP}" in storage.files)

        val windowsRoot = tempDir()
        val windows = SyncEngine(windowsRoot, "Windows", tempDir()) {}
        windows.prepare()
        windows.refresh(storage, "")
        assertTrue(File(windowsRoot, "Empty/Inner").isDirectory, "empty folder shown")
        assertTrue(File(windowsRoot, "Docs/a.txt.cloud").isFile)
        assertEquals(0, windows.upload(storage, "", "test"), "placeholders and known folders do not go up")
        assertEquals(2, windows.folderInfo(storage, "Docs").files)
        assertEquals(2, windows.fetchFolder(storage, "", "Docs"))
        assertEquals("b", File(windowsRoot, "Docs/b.txt").readText())
        assertEquals(2 to 0, windows.freeUpFolder(storage, "Docs"))
        assertTrue(File(windowsRoot, "Docs/b.txt.cloud").isFile)

        // deleted from the Windows side: gone from the storage, and from Linux at its next check
        windows.deleteFolder(storage, "Docs", "test")
        assertTrue(storage.files.keys.none { it.startsWith("Docs/") })
        assertTrue(!File(windowsRoot, "Docs").exists())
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
        storage.files.remove("a.txt.enc")
        File(linux.dir, "a.txt").writeText("a, edited")
        File(linux.dir, "a.txt").setLastModified(System.currentTimeMillis() + 5000)
        assertEquals(1, linux.upload(storage, "secret", "test"))
        assertTrue(File(linux.dir, "a.txt").isFile)
        // the whole backup gone (only the key file left): nothing is deleted here
        storage.files.keys.removeAll { it != Crypto.META_FILE }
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
            linux.move(storage, "Docs", "Papers", "test")
            assertTrue(File(linux.dir, "Papers/a.txt").isFile && !File(linux.dir, "Docs").exists())
            assertEquals(0, linux.upload(storage, password, "test"), "nothing to send again")
            linux.refresh(storage, password)
            assertTrue(File(linux.dir, "Papers/a.txt").isFile, "not taken for deleted")
            linux.move(storage, "Papers/a.txt", "Papers/b.txt", "test")
            assertTrue("Papers/b.txt" in linux.index(storage).files)
            linux.createFolder(storage, "Work/New", "test")
            assertTrue("Work/New" in linux.index(storage).folders)
            assertFailsWith<java.io.IOException> { linux.createFolder(storage, "Work/New", "test") }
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
        val copy = windows.fetch(storage, "", "notes.txt")
        copy.writeText("edited on windows")
        copy.setLastModified(System.currentTimeMillis() + 5000)
        windows.refresh(storage, "")
        assertEquals("edited on windows", copy.readText(), "an edit alone is left alone")
        File(linux.dir, "notes.txt").writeText("v2")
        File(linux.dir, "notes.txt").setLastModified(System.currentTimeMillis() + 9000)
        linux.upload(storage, "", "test")
        windows.refresh(storage, "")
        assertEquals("v2", copy.readText())
        val kept = winRoot.listFiles()!!.filter { it.name.startsWith("notes (") }
        assertEquals(1, kept.size)
        assertEquals("edited on windows", kept[0].readText())
    }

    @Test
    fun deletedGoesToTrashAndBack() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
            linux.prepare()
            File(linux.dir, "keep.txt").writeText("stays")
            File(linux.dir, "Docs").mkdirs()
            File(linux.dir, "Docs/a.txt").writeText("a")
            linux.upload(storage, password, "test")
            val winRoot = tempDir()
            val windows = SyncEngine(winRoot, "Windows", tempDir()) {}
            windows.prepare()
            windows.refresh(storage, password)
            val copy = windows.fetch(storage, password, "Docs/a.txt")
            windows.upload(storage, password, "test") // notes deletions are tracked from here on

            // deleted on linux: to the trash, and from windows
            File(linux.dir, "Docs/a.txt").delete()
            linux.upload(storage, password, "test")
            assertTrue(linux.index(storage).files.keys == setOf("keep.txt"), "gone from the cloud")
            val trash = linux.trash(storage)
            assertEquals(listOf("Docs/a.txt"), trash.map { it.path })
            windows.refresh(storage, password)
            assertTrue(!copy.exists(), "gone from the other device")

            // restored from windows: back in the cloud and downloaded there
            assertEquals(1, windows.restore(storage, password, trash.map { it.id }, "test"))
            assertEquals("a", copy.readText())
            assertTrue(linux.trash(storage).isEmpty())
            linux.upload(storage, password, "test")
            assertTrue("Docs/a.txt" in linux.index(storage).files, "a restored file is not deleted again")

            // purge
            windows.delete(storage, "Docs/a.txt", "test")
            assertEquals(1, linux.trash(storage).size)
            assertEquals(1, linux.purge(storage, null, "test"))
            assertTrue(linux.trash(storage).isEmpty())
        }
    }

    @Test
    fun freedUpOrChangedElsewhereIsNotDeleted() {
        val storage = MemoryStorage()
        val linux = SyncEngine(tempDir(), "Linux", tempDir()) {}
        linux.prepare()
        File(linux.dir, "a.txt").writeText("a")
        File(linux.dir, "b.txt").writeText("b")
        File(linux.dir, "c.txt").writeText("c")
        linux.upload(storage, "", "test")
        // freed up: a placeholder, not a deletion
        linux.freeUp(storage, "a.txt")
        linux.upload(storage, "", "test")
        assertTrue("a.txt" in linux.index(storage).files)
        // changed on another device meanwhile: the newer version stays
        val windows = SyncEngine(tempDir(), "Windows", tempDir()) {}
        windows.prepare()
        windows.refresh(storage, "")
        val wb = windows.fetch(storage, "", "b.txt")
        wb.writeText("b2")
        wb.setLastModified(System.currentTimeMillis() + 5000)
        windows.upload(storage, "", "test")
        File(linux.dir, "b.txt").delete()
        linux.upload(storage, "", "test")
        assertTrue("b.txt" in linux.index(storage).files)
        assertTrue(linux.trash(storage).isEmpty())
        // the whole folder emptied: rather a lost disk, nothing is deleted
        File(linux.dir, "c.txt").delete()
        File(linux.dir, "a.txt.cloud").delete()
        linux.upload(storage, "", "test")
        assertTrue("c.txt" in linux.index(storage).files)
    }

    @Test
    fun cancelledUploadLeavesNothing() {
        for (password in listOf("", "secret")) {
            val storage = MemoryStorage()
            val pc = SyncEngine(tempDir(), "Windows", tempDir()) {}
            pc.prepare()
            assertTrue(!SyncEngine.cancelUpload("big.bin"), "nothing going up")
            File(pc.dir, "big.bin").writeBytes(data(3 * 1024 * 1024))
            File(pc.dir, "a.txt").writeText("hello")
            val discarded = ArrayList<String>()
            pc.discard = { discarded += it.name; it.delete() }
            // stopped as soon as its percentage shows
            pc.progress = { what, done, total -> if (what == "↑ big.bin" && done < total) SyncEngine.cancelUpload("big.bin") }
            assertEquals(1, pc.upload(storage, password, "test"))
            assertTrue(storage.files.keys.none { it.startsWith("big.bin") }, "nothing of it in the storage")
            assertTrue(storage.files.keys.any { it.startsWith("a.txt") }, "the others go up")
            assertEquals(listOf("big.bin"), discarded)
            assertTrue(!File(pc.dir, "big.bin").exists())
            assertEquals(null, SyncEngine.sendingNow)
            assertEquals(0, pc.upload(storage, password, "test"), "nothing left to send")
        }
    }

    /** Only the backup folder is opened, whatever else the account holds, in the order of the server */
    @Test
    fun megaListsOnlyTheBackupFolder() {
        val s = Mega.Session("sid", ByteArray(16) { 7 }, "me", "a@b.c")
        val list = org.json.JSONArray()
        fun add(h: String, parent: String, type: Int, name: String, user: String = "me") {
            val k = ByteArray(if (type == 0) 32 else 16) { (it * 3 + h.hashCode()).toByte() }
            val attrs = Mega.encryptAttrs(org.json.JSONObject().put("n", name), if (type == 0) Mega.fileKey(k) else k)
            list.put(org.json.JSONObject().put("h", h).put("p", parent).put("t", type).put("s", 5)
                .put("a", Mega.b64(attrs)).put("k", user + ":" + Mega.b64(Mega.aesEcb(s.masterKey, k, decrypt = false))))
        }
        // children before their folder, and the roots in the middle
        add("f1", "d1", 0, "one.txt")
        add("d1", "top", 1, "Docs")
        list.put(org.json.JSONObject().put("h", "root").put("t", 2)).put(org.json.JSONObject().put("h", "bin").put("t", 4))
        add("other", "root", 1, "Photos")
        add("x", "other", 0, "x.jpg")
        add("nested", "other", 1, "BackupSync")
        add("y", "nested", 0, "y.jpg")
        add("top", "root", 1, "BackupSync")
        add("f2", "top", 0, "two.txt")
        add("f3", "top", 0, "two.txt")
        add("alien", "top", 0, "alien.txt", user = "someone")
        val nodes = Mega.readNodes(list, s, "BackupSync")
        assertEquals(listOf("f1", "d1", "root", "bin", "top", "f2", "f3"), nodes.map { it.handle })
        assertEquals(listOf("one.txt", "Docs", "", "", "BackupSync", "two.txt", "two.txt"), nodes.map { it.name })
        assertEquals(listOf("root", "bin"), Mega.readNodes(list, s, "Missing").map { it.handle })
    }

    /** The phone: a file it has follows the cloud, the ones it does not have leave no trace */
    @Test
    fun withoutPlaceholdersOnlyFilesHereAreUpdated() {
        val storage = MemoryStorage()
        val pcRoot = tempDir()
        val pc = SyncEngine(pcRoot, "Linux", tempDir()) {}
        val phoneRoot = tempDir()
        val phone = SyncEngine(phoneRoot, "Android", tempDir()) {}.apply { placeholders = false }
        pc.prepare()
        File(pcRoot, "Docs").mkdirs()
        File(pcRoot, "Docs/a.txt").writeText("one")
        File(pcRoot, "Docs/b.txt").writeText("other")
        pc.upload(storage, "", "test")
        phone.prepare()
        phone.fetch(storage, "", "Docs/a.txt")
        File(pcRoot, "Docs/a.txt").writeText("two")
        pc.upload(storage, "", "test")
        assertEquals(1, phone.refresh(storage, "", afterUpload = true))
        assertEquals("two", File(phoneRoot, "Docs/a.txt").readText())
        assertEquals(listOf("Docs/a.txt"), phoneRoot.walkTopDown().filter { it.isFile }.map { it.relativeTo(phoneRoot).path }.toList())
        assertEquals(0, phone.refresh(storage, ""))
    }

    /** The whole account is listed again only when the server has news, or in any doubt */
    @Test
    fun megaListsAgainOnlyAfterChanges() {
        val session = Mega.Session("sid", ByteArray(16) { 7 }, "me", "a@b.c")
        val list = org.json.JSONArray().put(org.json.JSONObject().put("h", "root").put("t", 2)).put(org.json.JSONObject().put("h", "bin").put("t", 4))
        fun add(h: String, parent: String, type: Int, name: String) {
            val k = ByteArray(if (type == 0) 32 else 16) { (it + h.hashCode()).toByte() }
            val attrs = Mega.encryptAttrs(org.json.JSONObject().put("n", name), if (type == 0) Mega.fileKey(k) else k)
            list.put(org.json.JSONObject().put("h", h).put("p", parent).put("t", type).put("s", 5)
                .put("a", Mega.b64(attrs)).put("k", "me:" + Mega.b64(Mega.aesEcb(session.masterKey, k, decrypt = false))))
        }
        add("top", "root", 1, "BackupSync")
        add("other", "root", 0, "secret.txt")
        add("f1", "top", 0, "one.txt")
        var full = 0
        var sn = 1
        val asked = ArrayList<String>()
        var news: (String) -> String = { if (it == "sn$sn") """{"w":"http://127.0.0.1/wait"}""" else """{"a":[{"a":"t"}],"sn":"sn$sn"}""" }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        fun answer(path: String, text: (com.sun.net.httpserver.HttpExchange) -> String) = server.createContext(path) { x ->
            x.requestBody.readBytes()
            val b = text(x).toByteArray()
            x.sendResponseHeaders(200, b.size.toLong())
            x.responseBody.use { it.write(b) }
        }
        answer("/cs") { full++; org.json.JSONArray().put(org.json.JSONObject().put("f", list).put("sn", "sn$sn")).toString() }
        answer("/sc") { x -> news(x.requestURI.query.substringAfter("sn=").substringBefore('&').also { asked += it }) }
        server.start()
        try {
            val dir = tempDir()
            // a new object each time, as in every sync of the phone
            fun names() = MegaStorage(Mega(session, "http://127.0.0.1:${server.address.port}"), "a@b.c", dir).list().keys.sorted()
            assertEquals(listOf("one.txt"), names())
            assertEquals(1, full)
            assertEquals(listOf("one.txt"), names())
            assertEquals(1, full, "nothing changed: not listed again")
            val kept = dir.listFiles()!!.single().readText()
            assertTrue("one.txt" !in kept && "other" !in kept, "names stay encrypted, other files are not kept")
            // added elsewhere
            add("f2", "top", 0, "two.txt"); sn = 2
            assertEquals(listOf("one.txt", "two.txt"), names())
            assertEquals(2, full)
            assertEquals(listOf("one.txt", "two.txt"), names())
            assertEquals(2, full)
            // deleted elsewhere
            list.remove(list.length() - 1); sn = 3
            assertEquals(listOf("one.txt"), names())
            assertEquals(3, full)
            // an old point, a busy server, an answer without a word: the full listing
            for (odd in listOf("-15", "-3", "{}", """{"a":[],"sn":"x"}""", "")) {
                val before = full
                news = { odd }
                assertEquals(listOf("one.txt"), names())
                assertEquals(before + 1, full, "after '$odd'")
            }
            // a broken file
            news = { """{"w":"http://127.0.0.1/wait"}""" }
            dir.listFiles()!!.single().writeText("{half")
            val before = full
            assertEquals(listOf("one.txt"), names())
            assertEquals(before + 1, full)
            // changed from here: the kept listing goes
            MegaStorage(Mega(session, "http://127.0.0.1:${server.address.port}"), "a@b.c", dir).apply { list() }.begin().delete("missing.txt")
            assertEquals(0, dir.listFiles()!!.size)
        } finally {
            server.stop(0)
        }
    }
}
