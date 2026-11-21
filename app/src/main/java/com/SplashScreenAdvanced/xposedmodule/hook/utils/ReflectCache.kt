package com.SplashScreenAdvanced.xposedmodule.hook.utils

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 进程级反射缓存
 *
 * 宿主类/成员在进程内稳定, 解析一次后复用 [Field]/[Method], 省去每次重复扫描与 resolver 分配。
 * 按 (运行时类, 成员名[, 参数个数]) 缓存并带负缓存；热重载时由 [clear] 清空。
 */
object ReflectCache {
    private data class FieldKey(val clazz: Class<*>, val name: String)
    private data class MethodKey(val clazz: Class<*>, val name: String, val paramCount: Int)

    private val fieldCache = ConcurrentHashMap<FieldKey, Field>()
    private val methodCache = ConcurrentHashMap<MethodKey, Method>()
    private val fieldMisses = ConcurrentHashMap.newKeySet<FieldKey>()
    private val methodMisses = ConcurrentHashMap.newKeySet<MethodKey>()

    fun clear() {
        fieldCache.clear()
        methodCache.clear()
        fieldMisses.clear()
        methodMisses.clear()
    }

    /** 解析 [clazz] (含父类) 中名为 [name] 的字段并缓存; 找不到返回 null */
    private fun resolveField(clazz: Class<*>, name: String): Field? {
        val key = FieldKey(clazz, name)
        fieldCache[key]?.let { return it }
        if (key in fieldMisses) return null
        val fieldName = name
        clazz.findField(superclasses = true) { this.name = fieldName }?.let {
            return it.makeAccessible().also { field -> fieldCache[key] = field }
        }
        fieldMisses += key
        return null
    }

    /** 解析 [clazz] (含父类) 中名为 [name]、参数个数为 [paramCount] 的首个方法并缓存; 找不到返回 null */
    private fun resolveMethod(clazz: Class<*>, name: String, paramCount: Int): Method? {
        val key = MethodKey(clazz, name, paramCount)
        methodCache[key]?.let { return it }
        if (key in methodMisses) return null
        val methodName = name
        clazz.findMethod(superclasses = true) {
            this.name = methodName
            parameterCount = paramCount
        }?.let {
            return it.makeAccessible().also { method -> methodCache[key] = method }
        }
        methodMisses += key
        return null
    }

    /** 读取 [instance] 中名为 [name] 的字段值 */
    @Suppress("UNCHECKED_CAST")
    fun <T> getField(instance: Any, name: String): T? =
        try {
            resolveField(instance.javaClass, name)?.get(instance) as? T
        } catch (_: Throwable) {
            null
        }

    /** 写入 [instance] 中名为 [name] 的字段值 */
    fun setField(instance: Any, name: String, value: Any?) {
        try {
            resolveField(instance.javaClass, name)?.set(instance, value)
        } catch (_: Throwable) {
        }
    }

    /** 调用 [instance] 中名为 [name] 的方法 (按方法名 + 参数个数解析首个匹配) */
    @Suppress("UNCHECKED_CAST")
    fun <T> invokeMethod(instance: Any, name: String, vararg args: Any?): T? =
        try {
            resolveMethod(instance.javaClass, name, args.size)?.invoke(instance, *args) as? T
        } catch (_: Throwable) {
            null
        }
}
