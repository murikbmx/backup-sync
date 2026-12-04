package io.github.murikbmx.backupsync

import android.app.Application
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import io.github.murikbmx.backupsync.core.Texts

class BackupSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        // messages of the shared code: its keys are the names of the string resources
        Texts.provider = { key, args ->
            val id = resources.getIdentifier(key, "string", packageName)
            if (id == 0) key else getString(id, *args)
        }
    }

    companion object {
        lateinit var instance: BackupSyncApp
            private set
    }
}

/** A string in the language of the phone (values/ English, values-ru/ Russian) */
fun str(@StringRes id: Int, vararg args: Any): String = BackupSyncApp.instance.getString(id, *args)

fun plural(@PluralsRes id: Int, n: Int): String = BackupSyncApp.instance.resources.getQuantityString(id, n, n)
