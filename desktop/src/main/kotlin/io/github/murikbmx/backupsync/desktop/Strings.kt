package io.github.murikbmx.backupsync.desktop

import org.w3c.dom.Element
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Texts from Android-style strings.xml files: the ones of the Android app plus the desktop ones.
 * Russian when the system language is Russian, English otherwise.
 */
object Strings {
    private val ru = Locale.getDefault().language == "ru"
    private val locale: Locale = if (ru) Locale.forLanguageTag("ru") else Locale.ENGLISH

    private class Table(val strings: Map<String, String>, val plurals: Map<String, Map<String, String>>)

    private fun load(path: String): Table {
        val strings = HashMap<String, String>()
        val plurals = HashMap<String, Map<String, String>>()
        val input = Strings::class.java.getResourceAsStream(path) ?: return Table(strings, plurals)
        val doc = input.use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }
        val list = doc.documentElement.childNodes
        for (i in 0 until list.length) {
            val e = list.item(i) as? Element ?: continue
            val name = e.getAttribute("name")
            when (e.tagName) {
                "string" -> strings[name] = unescape(e.textContent)
                "plurals" -> {
                    val items = HashMap<String, String>()
                    val children = e.getElementsByTagName("item")
                    for (j in 0 until children.length) {
                        val item = children.item(j) as Element
                        items[item.getAttribute("quantity")] = unescape(item.textContent)
                    }
                    plurals[name] = items
                }
            }
        }
        return Table(strings, plurals)
    }

    private fun unescape(s: String) = s.replace("\\'", "'").replace("\\\"", "\"").replace("\\n", "\n")

    private val tables: List<Table> = buildList {
        if (ru) {
            add(load("/strings/values-ru/strings.xml"))
            add(load("/android-strings/values-ru/strings.xml"))
        }
        add(load("/strings/values/strings.xml"))
        add(load("/android-strings/values/strings.xml"))
    }

    fun get(key: String, vararg args: Any): String {
        val s = tables.firstNotNullOfOrNull { it.strings[key] } ?: return key
        return if (args.isEmpty()) s else String.format(locale, s, *args)
    }

    fun plural(key: String, n: Int): String {
        val items = tables.firstNotNullOfOrNull { it.plurals[key] } ?: return "$n"
        val q = if (ru) {
            val m10 = n % 10
            val m100 = n % 100
            when {
                m10 == 1 && m100 != 11 -> "one"
                m10 in 2..4 && m100 !in 12..14 -> "few"
                else -> "many"
            }
        } else if (n == 1) "one" else "other"
        val s = items[q] ?: items["other"] ?: return "$n"
        return String.format(locale, s, n)
    }
}

fun s(key: String, vararg args: Any) = Strings.get(key, *args)
