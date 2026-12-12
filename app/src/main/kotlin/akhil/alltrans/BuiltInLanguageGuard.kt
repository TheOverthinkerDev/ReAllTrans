package akhil.alltrans

import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.LocaleList
import android.os.Process
import java.lang.reflect.Method

/**
 * system_server side of the built-in app language ("App language" in ReAllTrans).
 *
 * After a reboot Android dropped the language ReAllTrans had set for some apps
 * (seen on HyperOS / Android 17 with updated system apps such as Gmail and Google
 * Maps: their package_configs entry lost its locale_list right after boot), and
 * the app list then forgot the choice too. ReAllTrans owns the language of the
 * apps it set up, so in system_server:
 *  - every per-app language change goes through
 *    LocaleManagerService.setApplicationLocalesUnchecked(). A change that would
 *    drop a language chosen in ReAllTrans is let through only when it comes from
 *    another process (Settings, the app itself, `cmd locale`) or from ReAllTrans;
 *    changes made inside system_server on its own (boot, package monitor,
 *    backup) are blocked and logged with their stack;
 *  - in case the language is removed another way (ActivityTaskManager's
 *    PackageConfigPersister), it is put back when the user's storage is
 *    unlocked and shortly after such a removal.
 *
 * The chosen languages come from the [RemotePrefs.BUILT_IN] remote preferences
 * group (package name -> language tags), user 0 only.
 */
internal object BuiltInLanguageGuard {
    private const val TAG = "AllTrans: BuiltInLanguage:"
    private const val USER_SYSTEM = 0
    /** Re-checks after the user's storage is unlocked: apps and services start in waves. */
    private val SWEEP_DELAYS_MS = longArrayOf(5_000L, 60_000L, 180_000L)
    private const val RESTORE_DELAY_MS = 3_000L

    private val fromReAllTrans = ThreadLocal<Boolean>()
    private val fromOtherProcess = ThreadLocal<Boolean>()

    @Volatile private var service: Any? = null
    @Volatile private var unchecked: Method? = null
    @Volatile private var getUnchecked: Method? = null
    @Volatile private var recordClass: Class<*>? = null

    private val handler: Handler by lazy {
        Handler(HandlerThread("ReAllTransLocales").apply { start() }.looper)
    }

    /** Runs [block] as a change requested by ReAllTrans (never blocked). */
    fun <T> asReAllTrans(block: () -> T): T {
        val previous = fromReAllTrans.get()
        fromReAllTrans.set(true)
        try {
            return block()
        } finally {
            if (previous == null) fromReAllTrans.remove() else fromReAllTrans.set(previous)
        }
    }

    fun install(classLoader: ClassLoader) {
        val lms = try {
            Class.forName("com.android.server.locales.LocaleManagerService", false, classLoader)
        } catch (t: Throwable) {
            HookRuntime.log("$TAG LocaleManagerService not found: ${t.message}")
            return
        }
        recordClass = runCatching {
            Class.forName("com.android.server.locales.AppLocaleChangedAtomRecord", false, classLoader)
        }.getOrNull()
        unchecked = lms.declaredMethods.firstOrNull {
            it.name == "setApplicationLocalesUnchecked" && it.parameterTypes.size == 4
        }?.apply { isAccessible = true }
        getUnchecked = lms.declaredMethods.firstOrNull {
            it.name == "getApplicationLocalesUnchecked" && it.parameterTypes.size == 2
        }?.apply { isAccessible = true }

        lms.declaredConstructors.forEach { c ->
            runCatching {
                HookRuntime.hook(c, object : SafeHook() {
                    override fun afterHookedMethod(param: HookParam) {
                        service = param.thisObject
                    }
                })
            }.onFailure { HookRuntime.log("$TAG cannot hook LocaleManagerService constructor", it) }
        }

        // Public entry (binder service and shell command): remember whether the
        // request came from another process before the identity is cleared.
        val entries = HookRuntime.hookAllMethods(lms, "setApplicationLocales", object : SafeHook() {
            override fun beforeHookedMethod(param: HookParam) {
                fromOtherProcess.set(Binder.getCallingPid() != Process.myPid())
            }

            override fun afterHookedMethod(param: HookParam) {
                fromOtherProcess.remove()
            }
        })
        val guards = HookRuntime.hookAllMethods(lms, "setApplicationLocalesUnchecked", object : SafeHook() {
            override fun beforeHookedMethod(param: HookParam) = guard(param)
        })

        var persister = 0
        runCatching {
            val pcp = Class.forName("com.android.server.wm.PackageConfigPersister", false, classLoader)
            persister += HookRuntime.hookAllMethods(pcp, "loadUserPackages", object : SafeHook() {
                override fun afterHookedMethod(param: HookParam) {
                    if (param.args.getOrNull(0) == USER_SYSTEM) scheduleSweep("user storage unlocked")
                }
            })
            for (name in listOf("removePackage", "onPackageDataCleared", "onPackageUninstall")) {
                persister += HookRuntime.hookAllMethods(pcp, name, object : SafeHook() {
                    override fun afterHookedMethod(param: HookParam) {
                        val pkg = param.args.getOrNull(0) as? String ?: return
                        if (param.args.getOrNull(1) != USER_SYSTEM) return
                        val pin = pinned(pkg) ?: return
                        HookRuntime.log("$TAG PackageConfigPersister.$name($pkg) dropped the config of an app set to '$pin'\n${stack()}")
                        handler.postDelayed({ restore(pkg, pin, name) }, RESTORE_DELAY_MS)
                    }
                })
            }
        }.onFailure { HookRuntime.log("$TAG PackageConfigPersister hooks failed", it) }

        HookRuntime.log("$TAG installed (entry=$entries, guard=$guards, persister=$persister, restore=${unchecked != null && recordClass != null})")
    }

    private fun guard(param: HookParam) {
        val pkg = param.args.getOrNull(0) as? String ?: return
        if (param.args.getOrNull(1) != USER_SYSTEM) return
        val pin = pinned(pkg) ?: return
        val requested = (param.args.getOrNull(2) as? LocaleList)?.toLanguageTags().orEmpty()
        if (sameLanguage(requested, pin)) return
        val ours = fromReAllTrans.get() == true
        val external = fromOtherProcess.get() == true
        val record = param.args.getOrNull(3)
        HookRuntime.log(
            "$TAG $pkg '$pin' -> '$requested' (reallTrans=$ours, otherProcess=$external, " +
                "caller=${field(record, "mCaller")}, uid=${field(record, "mCallingUid")})" +
                if (ours || external) "" else "\n${stack()}"
        )
        if (ours || external) return
        // Made inside system_server on its own: keep the language chosen in ReAllTrans.
        param.setResult(null)
        HookRuntime.log("$TAG kept '$pin' for $pkg")
    }

    private fun scheduleSweep(reason: String) {
        for (delay in SWEEP_DELAYS_MS) handler.postDelayed({ sweep(reason) }, delay)
    }

    private fun sweep(reason: String) {
        val all = HookRuntime.remotePreferences(RemotePrefs.BUILT_IN)?.all ?: return
        for ((pkg, value) in all) {
            val pin = (value as? String)?.takeIf { it.isNotEmpty() } ?: continue
            restore(pkg, pin, reason)
        }
    }

    /** Puts [pin] back for [pkg] if Android no longer has it. */
    private fun restore(pkg: String, pin: String, reason: String) {
        val svc = service ?: return
        val set = unchecked ?: return
        try {
            val pm = field(svc, "mPackageManager") as? android.content.pm.PackageManager
            if (pm != null && runCatching { pm.getApplicationInfo(pkg, 0) }.isFailure) return // uninstalled
            val current = (getUnchecked?.invoke(svc, pkg, USER_SYSTEM) as? LocaleList)?.toLanguageTags().orEmpty()
            if (sameLanguage(current, pin)) return
            val record = recordClass?.getDeclaredConstructor(Int::class.javaPrimitiveType)
                ?.apply { isAccessible = true }?.newInstance(Process.myUid()) ?: return
            asReAllTrans { set.invoke(svc, pkg, USER_SYSTEM, LocaleList.forLanguageTags(pin), record) }
            HookRuntime.log("$TAG restored '$pin' for $pkg (was '$current', after $reason)")
        } catch (t: Throwable) {
            // Not installed any more, or the service refused: nothing to restore.
            HookRuntime.log("$TAG cannot restore '$pin' for $pkg: ${(t.cause ?: t)}")
        }
    }

    private fun pinned(pkg: String): String? =
        HookRuntime.remotePreferences(RemotePrefs.BUILT_IN)?.getString(pkg, null)?.takeIf { it.isNotEmpty() }

    /** "vi" matches "vi" and "vi-VN"; only the first (preferred) language counts. */
    private fun sameLanguage(actual: String, pin: String): Boolean {
        val first = actual.substringBefore(',')
        val wanted = pin.substringBefore(',')
        return first.equals(wanted, ignoreCase = true) || first.startsWith("$wanted-", ignoreCase = true)
    }

    private fun field(target: Any?, name: String): Any? = try {
        target?.javaClass?.getDeclaredField(name)?.apply { isAccessible = true }?.get(target)
    } catch (_: Throwable) {
        null
    }

    private fun stack(): String = Throwable().stackTrace
        .drop(2)
        .filterNot { it.className.startsWith("akhil.alltrans") || it.className.startsWith("io.github.libxposed") || it.className.startsWith("org.lsposed") }
        .take(14)
        .joinToString("\n") { "    at $it" }
}
