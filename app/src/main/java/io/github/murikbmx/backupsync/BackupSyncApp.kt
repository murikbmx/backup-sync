package io.github.murikbmx.backupsync

import android.app.Activity
import android.app.Application
import android.os.Bundle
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
        // syncing at once while a window of the app is on the screen, about every 15 minutes otherwise
        if (Prefs(this).configured) SyncWorker.schedule(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                started++
            }

            // the service is started once the window is in front: the system refuses it a moment earlier
            override fun onActivityResumed(activity: Activity) {
                if (!announced) { announced = true; SyncService.appShown(activity) }
            }

            override fun onActivityStopped(activity: Activity) {
                if (--started == 0) { announced = false; SyncService.appHidden() }
            }

            override fun onActivityCreated(activity: Activity, state: Bundle?) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    /** Windows of the app on the screen now */
    @Volatile private var started = 0
    private var announced = false

    companion object {
        lateinit var instance: BackupSyncApp
            private set

        /** A window of the app is on the screen */
        val visible get() = instance.started > 0
    }
}

/** A string in the language of the phone (values/ English, values-ru/ Russian) */
fun str(@StringRes id: Int, vararg args: Any): String = BackupSyncApp.instance.getString(id, *args)

fun plural(@PluralsRes id: Int, n: Int): String = BackupSyncApp.instance.resources.getQuantityString(id, n, n)
