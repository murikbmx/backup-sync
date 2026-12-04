package io.github.murikbmx.backupsync

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File

object Contacts {
    const val FILE_NAME = "contacts.vcf"

    // the photo column holds only the 96px thumbnail: the full photo (720px, as the contacts
    // provider keeps it) is read from its file, as LineageOS Contacts does for its gist backup
    private const val PHOTO_MAX_PX = 720
    private const val PHOTO_MAX_BYTES = 200 * 1024

    /** Writes every contact as vCard, with full size photos, into [file]. Returns the number of contacts. */
    fun export(context: Context, file: File): Int {
        val resolver = context.contentResolver
        val contacts = ArrayList<Pair<String, Long?>>()
        resolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.PHOTO_FILE_ID),
            null, null,
            ContactsContract.Contacts.SORT_KEY_PRIMARY
        )?.use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0) ?: continue
                contacts += key to (if (c.isNull(1)) null else c.getLong(1))
            }
        }
        val tmp = File(file.path + ".part")
        tmp.outputStream().buffered().use { out ->
            for ((key, photoFileId) in contacts) {
                val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, Uri.encode(key))
                var vcard = resolver.openInputStream(uri)?.use { it.readBytes().decodeToString() } ?: continue
                val photo = photoFileId?.let { fullPhoto(resolver, it) }
                if (photo != null) vcard = withPhoto(vcard, photo)
                out.write(vcard.toByteArray())
            }
        }
        // keep the old file (and its hash) when nothing changed, so the upload skips it
        if (file.isFile && file.readBytes().contentEquals(tmp.readBytes())) {
            tmp.delete()
        } else {
            file.delete()
            tmp.renameTo(file)
        }
        return contacts.size
    }

    /** The display photo as JPEG, at most 720px and 200 KB; null if there is none */
    private fun fullPhoto(resolver: ContentResolver, photoFileId: Long): ByteArray? {
        val uri = ContentUris.withAppendedId(ContactsContract.DisplayPhoto.CONTENT_URI, photoFileId)
        val raw = runCatching {
            resolver.openAssetFileDescriptor(uri, "r")?.use { it.createInputStream().readBytes() }
        }.getOrNull() ?: return null
        if (raw.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        val isJpeg = bounds.outMimeType == "image/jpeg"
        if (isJpeg && raw.size <= PHOTO_MAX_BYTES && maxOf(bounds.outWidth, bounds.outHeight) <= PHOTO_MAX_PX) return raw

        var bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        val side = maxOf(bmp.width, bmp.height)
        if (side > PHOTO_MAX_PX) {
            val scale = PHOTO_MAX_PX.toFloat() / side
            bmp = Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
        }
        var quality = 95
        while (true) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= PHOTO_MAX_BYTES || quality <= 40) return out.toByteArray()
            quality -= 10
        }
    }

    /** Replaces the PHOTO property (the thumbnail) of the vCard with [jpeg] */
    private fun withPhoto(vcard: String, jpeg: ByteArray): String {
        val lines = vcard.split(Regex("\r\n|\n"))
        val v3 = lines.any { it.trim().equals("VERSION:3.0", true) || it.trim().equals("VERSION:4.0", true) }
        val kept = ArrayList<String>()
        var inPhoto = false
        for (line in lines) {
            if (inPhoto) {
                // folded base64 lines start with whitespace; vCard 2.1 ends the value with an empty line
                if (line.isEmpty() || line[0] == ' ' || line[0] == '\t') continue
                inPhoto = false
            }
            if (line.startsWith("PHOTO", ignoreCase = true) && (line.length > 5 && (line[5] == ';' || line[5] == ':'))) {
                inPhoto = true
                continue
            }
            kept += line
        }
        val end = kept.indexOfFirst { it.trim().equals("END:VCARD", true) }
        if (end < 0) return vcard
        val photo = photoLine(Base64.encodeToString(jpeg, Base64.NO_WRAP), v3)
        val sb = StringBuilder()
        for (i in kept.indices) {
            if (i == end) sb.append(photo)
            if (i == kept.lastIndex && kept[i].isEmpty()) break
            sb.append(kept[i]).append("\r\n")
        }
        return sb.toString()
    }

    /** The same layout as the vCard builder of Android: lines of 75 chars, continuation lines start with a space */
    private fun photoLine(base64: String, v3: Boolean): String {
        val line = if (v3) "PHOTO;ENCODING=B;TYPE=JPEG:$base64" else "PHOTO;ENCODING=BASE64;JPEG:$base64"
        val sb = StringBuilder()
        var i = 0
        var max = 75
        while (i < line.length) {
            val n = minOf(max, line.length - i)
            if (i > 0) sb.append(' ')
            sb.append(line, i, i + n).append("\r\n")
            i += n
            max = 74
        }
        sb.append("\r\n")
        return sb.toString()
    }
}
