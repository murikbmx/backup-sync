package io.github.murikbmx.backupsync

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import java.io.File

object Contacts {
    const val FILE_NAME = "contacts.vcf"

    /** Writes every contact as vCard into [file]. Returns the number of contacts. */
    fun export(context: Context, file: File): Int {
        val resolver = context.contentResolver
        val keys = ArrayList<String>()
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts.LOOKUP_KEY),
            null, null,
            ContactsContract.Contacts.SORT_KEY_PRIMARY
        )?.use { c ->
            while (c.moveToNext()) c.getString(0)?.let(keys::add)
        }
        val tmp = File(file.path + ".part")
        tmp.outputStream().buffered().use { out ->
            for (key in keys) {
                val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, Uri.encode(key))
                resolver.openInputStream(uri)?.use { it.copyTo(out) }
            }
        }
        // keep the old file (and its hash) when nothing changed, so the upload skips it
        if (file.isFile && file.readBytes().contentEquals(tmp.readBytes())) {
            tmp.delete()
        } else {
            file.delete()
            tmp.renameTo(file)
        }
        return keys.size
    }
}
