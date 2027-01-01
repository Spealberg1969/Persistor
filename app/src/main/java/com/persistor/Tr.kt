package com.persistor

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.core.content.ContextCompat
import java.util.Collections
import java.util.WeakHashMap

/** Даёт доступ к строкам на выбранном языке из любого места, включая фоновую службу. */
class PersistorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        localizationContext = this
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                synchronized(activities) { activities.add(activity) }
            }

            override fun onActivityDestroyed(activity: Activity) {
                synchronized(activities) { activities.remove(activity) }
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    companion object {
        private val activities: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())

        fun finishAllActivities() {
            val snapshot = synchronized(activities) { activities.toList() }
            snapshot.forEach { activity ->
                if (!activity.isFinishing && !activity.isDestroyed) {
                    runCatching { activity.finishAndRemoveTask() }
                        .onFailure { runCatching { activity.finishAffinity() } }
                }
            }
        }
    }
}

private var localizationContext: Context? = null
private val formatSpec = Regex("%(\\d+)\\$(?:\\.\\d+)?[sdf]")

internal fun tr(id: Int, vararg args: Any?): String {
    // В JVM-тестах контекста нет.
    val context = localizationContext ?: return "#$id ${args.joinToString()}"
    // getContextForLanguage нужен для языка приложения на Android 12 и ниже.
    val text = ContextCompat.getContextForLanguage(context).getString(id)
    if (args.isEmpty()) return text
    // Значения уже отформатированы вызывающим кодом, поэтому подставляются как строки.
    return String.format(formatSpec.replace(text) { "%" + it.groupValues[1] + "\$s" }, *args)
}
