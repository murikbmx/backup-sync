package io.github.murikbmx.backupsync

import android.content.ContentResolver
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.Locale

/**
 * Drops the vCards of contacts that are already on the phone, so restoring a backup again
 * doesn't duplicate them (the same rules as the LineageOS Contacts gist backup):
 * a contact is already there when one with the same name shares a phone number or email,
 * or has the same name and neither has any.
 */
object DuplicateFilter {
    class Result(val vcards: String, val imported: Int, val skipped: Int)

    private val VCARD = Regex("^BEGIN:VCARD\\s*$.*?^END:VCARD\\s*$", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))
    private const val PHONE_DIGITS = 10

    fun filter(resolver: ContentResolver, vcards: String): Result {
        val blocks = VCARD.findAll(vcards).map { it.value }.toList()
        val existing = loadExisting(resolver)
        val kept = StringBuilder()
        var skipped = 0
        for (block in blocks) {
            val entry = runCatching { parse(block) }.getOrNull() // unparsable: imported as is rather than lost
            if (entry != null && isDuplicate(entry, existing)) {
                skipped++
                continue
            }
            kept.append(block).append("\r\n")
        }
        return Result(kept.toString(), blocks.size - skipped, skipped)
    }

    private class Entry(val name: String, val keys: Set<String>)

    private fun isDuplicate(entry: Entry, existing: Map<String, Set<String>>): Boolean {
        val keys = existing[entry.name] ?: return false
        if (entry.keys.isEmpty()) return true
        return entry.keys.any { it in keys }
    }

    /** name of every contact on the phone -> its phone and email keys */
    private fun loadExisting(resolver: ContentResolver): Map<String, MutableSet<String>> {
        val existing = HashMap<String, MutableSet<String>>()
        resolver.query(Contacts.CONTENT_URI, arrayOf(Contacts.DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) existing.getOrPut(normalizeName(c.getString(0))) { HashSet() }
        }
        resolver.query(
            Data.CONTENT_URI, arrayOf(Data.DISPLAY_NAME, Data.MIMETYPE, Data.DATA1),
            "${Data.MIMETYPE} IN (?, ?)", arrayOf(Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val keys = existing.getOrPut(normalizeName(c.getString(0))) { HashSet() }
                val key = if (c.getString(1) == Phone.CONTENT_ITEM_TYPE) phoneKey(c.getString(2)) else emailKey(c.getString(2))
                if (key != null) keys += key
            }
        }
        return existing
    }

    /** Name, phones and emails of one vCard (2.1 or 3.0, as Android writes them) */
    private fun parse(block: String): Entry {
        var name: String? = null
        var structured: String? = null
        val keys = HashSet<String>()
        for (line in unfold(block)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val head = line.substring(0, colon)
            val parts = head.split(';')
            val prop = parts[0].substringAfterLast('.').uppercase(Locale.ROOT) // "item1.EMAIL" -> EMAIL
            if (prop != "FN" && prop != "N" && prop != "TEL" && prop != "EMAIL") continue
            val value = decode(line.substring(colon + 1), parts.drop(1))
            when (prop) {
                "FN" -> name = value
                "N" -> structured = value
                "TEL" -> phoneKey(value)?.let(keys::add)
                "EMAIL" -> emailKey(value)?.let(keys::add)
            }
        }
        if (name.isNullOrBlank() && structured != null) {
            // N: family;given;middle;prefix;suffix -> "given middle family"
            val n = structured.split(';')
            name = listOfNotNull(n.getOrNull(3), n.getOrNull(1), n.getOrNull(2), n.getOrNull(0), n.getOrNull(4))
                .filter { it.isNotBlank() }.joinToString(" ")
        }
        return Entry(normalizeName(name), keys)
    }

    /** Joins folded lines: a leading space (3.0, base64) or a trailing "=" (2.1 quoted-printable) */
    private fun unfold(block: String): List<String> {
        val out = ArrayList<String>()
        for (raw in block.split(Regex("\r\n|\n"))) {
            val last = out.lastOrNull()
            if (last != null && raw.isNotEmpty() && (raw[0] == ' ' || raw[0] == '\t')) {
                out[out.lastIndex] = last + raw.substring(1)
            } else if (last != null && last.endsWith("=") && last.contains("QUOTED-PRINTABLE", ignoreCase = true)) {
                out[out.lastIndex] = last.dropLast(1) + raw
            } else {
                out += raw
            }
        }
        return out
    }

    private fun decode(value: String, params: List<String>): String {
        val upper = params.map { it.uppercase(Locale.ROOT) }
        val charset = params.firstOrNull { it.startsWith("CHARSET=", true) }?.substringAfter('=')
            ?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
        val text = if (upper.any { it == "ENCODING=QUOTED-PRINTABLE" || it == "QUOTED-PRINTABLE" }) {
            quotedPrintable(value, charset)
        } else value
        // 3.0 escapes: "\," "\;" "\\" "\n"
        return text.replace("\\n", " ").replace("\\N", " ").replace(Regex("\\\\(.)"), "$1")
    }

    private fun quotedPrintable(s: String, charset: Charset): String {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '=' && i + 2 < s.length) {
                val hex = s.substring(i + 1, minOf(i + 3, s.length))
                val b = hex.toIntOrNull(16)
                if (hex.length == 2 && b != null) {
                    out.write(b)
                    i += 3
                    continue
                }
            }
            out.write(ch.toString().toByteArray(charset))
            i++
        }
        return out.toString(charset.name())
    }

    private fun normalizeName(name: String?): String =
        name?.trim()?.replace(Regex("\\s+"), " ")?.lowercase(Locale.ROOT) ?: ""

    private fun phoneKey(number: String?): String? {
        val digits = number?.replace(Regex("[^0-9]"), "") ?: return null
        return if (digits.isEmpty()) null else "p:" + digits.takeLast(PHONE_DIGITS)
    }

    private fun emailKey(address: String?): String? =
        if (address.isNullOrBlank()) null else "e:" + address.trim().lowercase(Locale.ROOT)
}
