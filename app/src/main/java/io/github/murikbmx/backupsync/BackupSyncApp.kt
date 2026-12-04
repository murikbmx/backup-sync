package io.github.murikbmx.backupsync

import android.app.Application
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

class BackupSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    companion object {
        lateinit var instance: BackupSyncApp
            private set
    }
}

/** A string in the language of the phone (values/ English, values-ru/ Russian) */
fun str(@StringRes id: Int, vararg args: Any): String = BackupSyncApp.instance.getString(id, *args)

fun plural(@PluralsRes id: Int, n: Int): String = BackupSyncApp.instance.resources.getQuantityString(id, n, n)
