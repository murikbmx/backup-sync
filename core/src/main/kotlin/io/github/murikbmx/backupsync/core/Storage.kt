package io.github.murikbmx.backupsync.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Where the backup lives: a GitHub repo or a MEGA folder */
interface Storage {
    /**
     * A stored file; [sha] is the git blob hash of its stored bytes (as uploaded, encrypted or not),
     * [size] the number of stored bytes (-1 if unknown)
     */
    class Remote(val id: String, val sha: String, val size: Long = -1)

    /** Every file, by its path ("Android/contacts.vcf") */
    fun list(): Map<String, Remote>

    /**
     * [list], or one of the last minute if there is one: enough to find a file to download.
     * Not for deciding what to send or delete, unless the listing was made by the same sync.
     */
    fun recent(): Map<String, Remote> = list()

    /** Writes the stored bytes of [file] to [out] as they arrive (not closed here) */
    fun read(file: Remote, out: OutputStream)

    /** Largest file this storage takes, in stored bytes */
    val maxFile: Long

    /** Changes that are applied together: one commit on GitHub, uploads one by one on MEGA */
    fun begin(): Batch

    interface Batch {
        /**
         * Stores [size] bytes read from [data] (closed here) as [path].
         * Returns the git blob hash of the stored bytes.
         */
        fun put(path: String, size: Long, data: InputStream): String
        fun delete(path: String)
        /** Moves or renames the stored [file] at [from] to [to], without sending it again */
        fun move(from: String, to: String, file: Remote)
        /** Removes the folder itself where the storage has folders (MEGA); its files are deleted one by one too */
        fun deleteFolder(path: String) {}
        /** Applies the changes; nothing happens if there are none */
        fun commit(message: String)
    }

    /** A name for the state file (hashes of what was last synced), unique per storage */
    val stateName: String
}

fun Storage.readBytes(file: Storage.Remote): ByteArray = ByteArrayOutputStream().also { read(file, it) }.toByteArray()

fun Storage.Batch.put(path: String, bytes: ByteArray): String = put(path, bytes.size.toLong(), bytes.inputStream())
