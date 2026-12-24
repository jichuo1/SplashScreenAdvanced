package com.SplashScreenAdvanced.xposedmodule.hook.systemui

import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.SplashScreenAdvanced.xposedmodule.data.StartingWindowInfo
import com.SplashScreenAdvanced.xposedmodule.data.preference.Preferences
import com.SplashScreenAdvanced.xposedmodule.hook.SystemUIHooker
import com.SplashScreenAdvanced.xposedmodule.hook.base.BaseHookHandler
import com.SplashScreenAdvanced.xposedmodule.hook.base.HookParam
import com.SplashScreenAdvanced.xposedmodule.hook.utils.DeferredRemovalQueue
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookCallScope
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.getMapPrefs
import com.SplashScreenAdvanced.xposedmodule.hook.utils.HookExt.printLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ReflectCache
import com.SplashScreenAdvanced.xposedmodule.hook.utils.ScopeRule
import com.SplashScreenAdvanced.xposedmodule.hook.utils.SplashOutcomeLog
import com.SplashScreenAdvanced.xposedmodule.hook.utils.StartingTaskRegistry
import com.SplashScreenAdvanced.xposedmodule.utils.XMLog
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 处理启动遮罩渲染会话、强制显示样式、任务持续时长与热重载同步。 */
object GenerateHookHandler : BaseHookHandler() {
    internal class RenderSession(val entered: Boolean) {
        var activityInfo: ActivityInfo? = null
        var except: Boolean = true
        val icon = IconHookHandler.RenderState()
        var tmpAttrs: Any? = null
        var backgroundColorOverride: Int? = null
    }

    private data class StartingTask(val packageName: String, val durationMs: Long)
    private val calls = HookCallScope<RenderSession>()
    private val tasks = StartingTaskRegistry<StartingTask>(SystemClock::uptimeMillis)
    private val removals = DeferredRemovalQueue()
    internal val currentSession get() = calls.current
    val currentActivityInfo: ActivityInfo? get() = currentSession?.activityInfo
    val currentApplicationInfo: ApplicationInfo? get() = currentActivityInfo?.applicationInfo
    val currentPackageName: String get() = currentActivityInfo?.packageName.orEmpty()
    val currentComponentName: String get() = currentActivityInfo?.name.orEmpty()
    val currentActivity: String get() = currentActivityInfo?.targetActivity ?: "unknown activity"
    val exceptCurrentApp: Boolean get() = currentSession?.except != false
    val isHooking: Boolean get() = currentSession?.activityInfo != null

    private val firstContentViewLogged = AtomicBoolean(false)
    @Volatile private var warnedNoSuggestArg = false
    @Volatile private var suggestTypeFieldName: String? = null
    @Volatile private var warnedNoSuggestField = false
    private val activityInfoFields = ConcurrentHashMap<Class<*>, Field>()
    private val activityInfoFieldMisses = ConcurrentHashMap.newKeySet<Class<*>>()

    private fun resolveSuggestTypeField(clazz: Class<*>): String? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            cur.declaredFields.firstOrNull {
                it.type == Int::class.javaPrimitiveType && it.name.contains("suggest", ignoreCase = true)
            }?.let { return it.name }
            cur = cur.superclass
        }
        return null
    }

    override fun onHook() {
        SystemUIHooker.Members.makeSplashScreenContentView.addBeforeHook({ true }) {
            val session = RenderSession(removals.enterCall())
            calls.enter(session)
            if (!session.entered) return@addBeforeHook
            if (firstContentViewLogged.compareAndSet(false, true)) {
                XMLog.i { "****** makeSplashScreenContentView(): first invocation" }
            }
            val activityInfo = resolveActivityInfo(this) ?: run {
                XMLog.w { "makeSplashScreenContentView(): ActivityInfo extraction failed, args=${args.contentToString()}" }
                return@addBeforeHook
            }
            session.activityInfo = activityInfo
            session.except = isExcept(activityInfo.packageName)
            if (session.except) {
                SplashOutcomeLog.note(
                    activityInfo.packageName,
                    "out of custom scope (${if (prefs.get(Preferences.Scope.IS_CUSTOM_SCOPE_EXCEPTION_MODE)) "excluded" else "not selected"})",
                )
            }
            tasks.put(taskId(this, creation = true), StartingTask(
                activityInfo.packageName,
                if (session.except) 0L else minimumDuration(activityInfo.packageName),
            ))
            printLog { "****** $currentPackageName; $currentActivity: makeSplashScreenContentView(): ${if (exceptCurrentApp) "except" else "allow"}" }

            if (prefs.get(Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN) && !exceptCurrentApp) {
                val intIdx = (0 until argCount).firstOrNull { argOrNull(it) is Int } ?: -1
                if (intIdx >= 0) {
                    args(intIdx).set(StartingWindowInfo.STARTING_WINDOW_TYPE_SPLASH_SCREEN)
                } else if (!warnedNoSuggestArg) {
                    warnedNoSuggestArg = true
                    XMLog.w { "makeSplashScreenContentView(): forceEnable but no Int arg; args=${args.joinToString { it?.javaClass?.simpleName ?: "null" }}" }
                }
            }
        }

        SystemUIHooker.Members.makeSplashScreenContentView.addAfterHook({ true }) {
            val session = calls.current ?: return@addAfterHook
            try {
                session.icon.steeredTmpAttrs?.let { ReflectCache.setField(it, "mIconBgColor", 0) }
            } finally {
                calls.exit()
                if (session.entered) removals.exitCall()
            }
        }

        SystemUIHooker.Members.chooseStyle_SplashViewBuilder.addBeforeHook({ true }) {
            if (!shouldForceSplashStyle() || argOrNull(0) !is Int) return@addBeforeHook
            args(0).set(StartingWindowInfo.STARTING_WINDOW_TYPE_SPLASH_SCREEN)
            printLog { "chooseStyle(): force SPLASH_SCREEN for $currentPackageName" }
        }

        SystemUIHooker.Members.canUseIcon_SplashscreenContentDrawer.addBeforeHook({ true }) {
            if (shouldForceSplashStyle()) resultTrue()
        }

        SystemUIHooker.Members.build_StartingWindowViewBuilder.addBeforeHook({ true }) {
            if (!shouldForceSplashStyle()) return@addBeforeHook
            val chooseMember = SystemUIHooker.Members.chooseStyle_SplashViewBuilder.member as? Method
            if (chooseMember?.parameterTypes?.firstOrNull() == Int::class.javaPrimitiveType) return@addBeforeHook
            val builder = instance ?: return@addBeforeHook
            val fieldName = suggestTypeFieldName ?: resolveSuggestTypeField(builder.javaClass).also { suggestTypeFieldName = it ?: "" }
            if (fieldName.isNullOrEmpty()) {
                if (!warnedNoSuggestField) {
                    warnedNoSuggestField = true
                    XMLog.w { "build(): chooseStyle absent and no suggest-type int field" }
                }
                return@addBeforeHook
            }
            ReflectCache.setField(builder, fieldName, StartingWindowInfo.STARTING_WINDOW_TYPE_SPLASH_SCREEN)
        }

        SystemUIHooker.Members.removeStartingWindow.addReplaceHook({ true }) {
            if (!removals.enterCall()) return@addReplaceHook callOriginal()
            try {
                val task = tasks.take(taskId(this, creation = false))
                if (task == null || task.durationMs <= 0L) return@addReplaceHook callOriginal()
                printLog { "removeStartingWindow(): remove ${task.packageName} after ${task.durationMs} ms" }
                if (delayCallOriginal(task.durationMs, instance, Array(argCount) { argOrNull(it) })) null else callOriginal()
            } finally {
                removals.exitCall()
            }
        }
    }

    private fun shouldForceSplashStyle(): Boolean =
        prefs.get(Preferences.Display.FORCE_ENABLE_SPLASH_SCREEN) && !exceptCurrentApp && currentPackageName.isNotEmpty()

    private fun resolveActivityInfo(param: HookParam): ActivityInfo? {
        (param.argOrNull(1) as? ActivityInfo)?.let { return it }
        param.argOrNull(1)?.let { arg ->
            ReflectCache.getField<ActivityInfo>(arg, "targetActivityInfo")?.let { return it }
            ReflectCache.getField<Any>(arg, "taskInfo")?.let { ReflectCache.getField<ActivityInfo>(it, "topActivityInfo") }?.let { return it }
            extractActivityInfo(arg)?.let { return it }
        }
        return (0 until param.argCount).firstNotNullOfOrNull { param.argOrNull(it) as? ActivityInfo }
    }

    private fun minimumDuration(packageName: String): Long = (
        if (packageName in prefs.get(Preferences.AppList.MIN_DURATION_LIST)) {
            getMapPrefs(Preferences.AppList.MIN_DURATION_CONFIG_MAP)[packageName]?.toLongOrNull() ?: 0L
        } else prefs.get(Preferences.Display.MIN_DURATION).toLong()
        ).coerceAtLeast(0L)

    private fun taskId(param: HookParam, creation: Boolean): Int? =
        (0 until param.argCount).firstNotNullOfOrNull { idx ->
            val arg = param.argOrNull(idx)
            if (arg == null || arg is ActivityInfo || arg is Int) null else {
                val info = if (creation) ReflectCache.getField<Any>(arg, "taskInfo") else arg
                info?.let { ReflectCache.getField<Int>(it, "taskId") }?.takeIf { it >= 0 }
            }
        }

    private fun extractActivityInfo(arg: Any): ActivityInfo? {
        val cls0 = arg.javaClass
        if (cls0 in activityInfoFieldMisses) return null
        activityInfoFields[cls0]?.let { return runCatching { it.get(arg) as? ActivityInfo }.getOrNull() }
        var cls: Class<*>? = cls0
        while (cls != null) {
            cls.declaredFields.firstOrNull { ActivityInfo::class.java.isAssignableFrom(it.type) }?.let { f ->
                f.isAccessible = true
                activityInfoFields[cls0] = f
                return runCatching { f.get(arg) as? ActivityInfo }.getOrNull()
            }
            cls = cls.superclass
        }
        activityInfoFieldMisses += cls0
        return null
    }

    private fun delayCallOriginal(duration: Long, instance: Any?, args: Array<Any?>): Boolean {
        val looper = Looper.myLooper() ?: return false
        val method = SystemUIHooker.Members.removeStartingWindow.member as? Method ?: return false
        val invoker: XposedInterface.Invoker<*, Method> = module.getInvoker(method)
        invoker.setType(XposedInterface.Invoker.Type.Origin())
        val argsCopy = args.copyOf()
        return removals.schedule({ Handler(looper).postDelayed(it, duration) }) {
            runCatching { invoker.invoke(instance, *argsCopy) }.onFailure { XMLog.e(it) }
        }
    }

    fun prepareHotReload(): Boolean = removals.prepareReload()

    internal fun isExcept(packageName: String = currentPackageName): Boolean {
        if (packageName.isBlank()) return true
        if (!prefs.get(Preferences.Scope.ENABLE_CUSTOM_SCOPE)) return false
        return ScopeRule.isExcept(
            packageName = packageName,
            customScopeEnabled = true,
            exceptionMode = prefs.get(Preferences.Scope.IS_CUSTOM_SCOPE_EXCEPTION_MODE),
            scopeList = prefs.get(Preferences.AppList.CUSTOM_SCOPE_LIST),
            forceShowPackages = if (prefs.get(Preferences.Display.FORCE_SHOW_SPLASH_SCREEN)) {
                prefs.get(Preferences.AppList.FORCE_SHOW_SPLASH_SCREEN_LIST)
            } else emptySet(),
        )
    }
}
