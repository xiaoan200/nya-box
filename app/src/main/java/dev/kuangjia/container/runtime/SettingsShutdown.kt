package dev.kuangjia.container.runtime

import android.app.Activity
import android.app.Application
import android.content.SharedPreferences
import android.os.*
import java.io.File

/** One settings lifecycle/persistence barrier. No UI-thread disk drain or optimistic saved ACK. */
object SettingsShutdown : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private val activities = linkedSetOf<Activity>()
    @JvmField val preferenceLock = Any()
    private val preferences = linkedMapOf<File, SharedPreferences>()
    @Volatile private var enabled = false
    private var installed: Application? = null
    var closing = false; private set
    fun install(application: Application) {
        check(installed == null) { "Settings lifecycle is already installed" }
        application.registerActivityLifecycleCallbacks(this)
        installed = application
        enabled = true
    }
    @JvmStatic fun track(file: File, prefs: SharedPreferences) = synchronized(preferenceLock) {
        if (enabled) preferences[file] = prefs
    }
    @JvmStatic fun untrack(file: File): Boolean = synchronized(preferenceLock) {
        preferences.remove(file) != null
    }
    /** prepare-failure cleanup; caller preserves any cleanup failure as suppressed. */
    fun clear() {
        enabled = false
        try { installed?.unregisterActivityLifecycleCallbacks(this) }
        finally {
            installed = null
            synchronized(preferenceLock) { preferences.clear() }
            activities.clear()
        }
    }
    fun requireOpen() { check(!closing) { "模块设置正在关闭，必须重启 guest 后再启动组件" } }
    // GuestRuntime is gated on native hidden-API exemption. A denied drain is returned
    // as a failed ACK, never treated as persisted; Android versions still need testing.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi", "BlockedPrivateApi")
    fun request(reply: (Throwable?) -> Unit) {
        if (!enabled) { reply(null); return }
        if (closing) { reply(IllegalStateException("模块设置关闭未完成，切换已中止")); return }
        closing = true
        val deadline = SystemClock.elapsedRealtime() + 8000
        var done = false
        var draining = false
        lateinit var poll: Runnable
        fun finish(error: Throwable?) {
            if(done) return
            done = true; main.removeCallbacks(poll)
            var failure = error
            if (failure == null) try { clear() } catch (cleanup: Throwable) { failure = cleanup }
            val outcome = failure
            runCatching { RuntimeLog.line("MODULE_SETTINGS_CLOSE " + if(outcome==null) "PERSISTED" else "FAILED type=${outcome.javaClass.name}") }
            reply(outcome)
        }
        poll = Runnable {
            if(done) return@Runnable
            if(SystemClock.elapsedRealtime() >= deadline) {
                finish(IllegalStateException("模块设置生命周期或配置写入超时；未停止进程")); return@Runnable
            }
            if(activities.isEmpty() && !draining) {
                draining = true
                // Main queue turn after onDestroy lets subclass cleanup complete first.
                try {
                    GuestServices.destroyAll()
                } catch(t: Throwable) { finish(t); return@Runnable }
                Thread({
                    val result = runCatching {
                        Class.forName("android.app.QueuedWork").getDeclaredMethod("waitToFinish").apply { isAccessible=true }.invoke(null)
                        synchronized(preferenceLock) {
                            for((file,prefs) in preferences) {
                                val checked=ModulePreferences.validate(file)
                                check(prefs.edit().commit()) { "模块配置写入屏障失败" }
                                // SharedPreferences.commit() is the platform's synchronous write
                                // barrier. A second XML parse/equality check is not equivalent to
                                // Android's reader on all OEM builds and can reject a valid write.
                                RuntimeLog.line("MODULE_SETTINGS_PREF_COMMITTED file=${checked.name}")
                            }
                        }
                    }
                    // Failure messages may contain configuration values.
                    val failure=result.exceptionOrNull()?.let {
                        runCatching { RuntimeLog.line("MODULE_SETTINGS_VERIFY_FAILED type=${it.javaClass.name}") }
                        IllegalStateException("模块设置写入核对失败：${it.javaClass.name}", it)
                    }
                    main.post { finish(failure) }
                }, "module-settings-drain").apply { isDaemon=true; start() }
            }
            main.postDelayed(poll,50)
        }
        try { activities.toList().forEach { it.finish() }; main.post(poll) }
        catch(t: Throwable) { finish(t) }
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) { activities += activity; if(closing) activity.finish() }
    override fun onActivityDestroyed(activity: Activity) { activities -= activity }
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityResumed(activity: Activity) {}
    override fun onActivityPaused(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
}
