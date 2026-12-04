package io.github.murikbmx.backupsync.core

/**
 * Messages of the shared code, by key. Each app plugs in its own translations:
 * Android its string resources (the keys are the resource names), the desktop app its own tables.
 */
object Texts {
    var provider: (key: String, args: Array<out Any>) -> String = { key, args -> key + args.joinToString(" ", " ") }
}

fun t(key: String, vararg args: Any): String = Texts.provider(key, args)
