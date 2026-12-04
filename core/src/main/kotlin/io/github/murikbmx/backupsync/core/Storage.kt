package io.github.murikbmx.backupsync.core

/** Where the backup lives: a GitHub repo or a MEGA folder */
interface Storage {
    /**
     * A stored file; [sha] is the git blob hash of its stored bytes (as uploaded, encrypted or not),
     * [size] the number of stored bytes (-1 if unknown)
     */
    class Remote(val id: String, val sha: String, val size: Long = -1)

    /** Every file, by its path ("Android/contacts.vcf") */
    fun list(): Map<String, Remote>

    fun read(file: Remote): ByteArray

    /** Changes that are applied together: one commit on GitHub, uploads one by one on MEGA */
    fun begin(): Batch

    interface Batch {
        fun put(path: String, bytes: ByteArray)
        fun delete(path: String)
        /** Applies the changes; nothing happens if there are none */
        fun commit(message: String)
    }

    /** A name for the state file (hashes of what was last synced), unique per storage */
    val stateName: String
}
