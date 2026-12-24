package com.SplashScreenAdvanced.xposedmodule.hook.utils

import io.github.jichuo1.meguviz.ref.api.descriptor.MemberKind
import io.github.jichuo1.meguviz.ref.api.query.Hierarchy
import io.github.jichuo1.meguviz.ref.api.query.QuerySpec
import io.github.jichuo1.meguviz.ref.api.query.Selection
import io.github.jichuo1.meguviz.ref.api.result.ResolutionStatus
import io.github.jichuo1.meguviz.ref.scope.CodeScope
import java.lang.reflect.AccessibleObject
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass

/** 宿主成员查找（经 MeguvizRef `CodeScope` + `QuerySpec` + 批处理复用与正/负缓存）。 */
internal class MemberQuery {
    var name: String? = null
    var parameterCount: Int = -1
    var returnType: Class<*>? = null
    private var countPredicate: ((Int) -> Boolean)? = null
    private var exactParameters: Array<Class<*>>? = null
    private var parameterPredicate: ((List<Class<*>>) -> Boolean)? = null

    fun parameterCount(predicate: (Int) -> Boolean) { countPredicate = predicate }
    fun parameters(vararg types: KClass<*>) { exactParameters = Array(types.size) { types[it].java } }
    fun parameters(predicate: (List<Class<*>>) -> Boolean) { parameterPredicate = predicate }
    fun emptyParameters() { exactParameters = emptyArray() }

    internal val needsPostFilter: Boolean get() = countPredicate != null || parameterPredicate != null || returnType != null

    internal fun cacheKeyOrNull(owner: Class<*>, kind: MemberKind, hierarchy: Hierarchy): LookupCacheKey? =
        if (needsPostFilter) null else LookupCacheKey(owner, kind, hierarchy, name, parameterCount, exactParameters?.toList())

    internal fun toSpec(owner: Class<*>, kind: MemberKind, hierarchy: Hierarchy): QuerySpec =
        QuerySpec.builder(owner, kind).hierarchy(hierarchy).apply {
            name?.let(::name)
            val exact = exactParameters
            if (exact != null) parameters(*exact) else if (parameterCount >= 0) parameterCount(parameterCount)
            selection(if (needsPostFilter) Selection.ALL else Selection.FIRST)
        }.build()

    internal fun accepts(member: Member): Boolean {
        val types = when (member) {
            is Method -> {
                if (returnType != null && member.returnType != returnType) return false
                member.parameterTypes
            }
            is Constructor<*> -> member.parameterTypes
            else -> return true
        }
        return (countPredicate?.invoke(types.size) ?: true) && (parameterPredicate?.invoke(types.asList()) ?: true)
    }
}

internal data class LookupCacheKey(
    val owner: Class<*>,
    val kind: MemberKind,
    val hierarchy: Hierarchy,
    val name: String?,
    val parameterCount: Int,
    val exactParameters: List<Class<*>>?,
)

private val acceptedStatuses = setOf(ResolutionStatus.RESOLVED, ResolutionStatus.ALL_MATCHES, ResolutionStatus.PARTIAL)

private class BatchSession(val loader: ClassLoader, val scope: CodeScope) : AutoCloseable {
    override fun close() { try { scope.close() } catch (_: Throwable) {} }
}

private val activeBatch = ThreadLocal<BatchSession?>()
private val memberHitCache = ConcurrentHashMap<LookupCacheKey, Member>()
private val memberMissCache = ConcurrentHashMap.newKeySet<LookupCacheKey>()

internal fun clearMemberLookupCache() {
    memberHitCache.clear()
    memberMissCache.clear()
}

internal fun <T> withMemberLookupBatch(loader: ClassLoader?, block: () -> T): T {
    val effective = loader ?: ClassLoader.getSystemClassLoader()
    val previous = activeBatch.get()
    if (previous != null && previous.loader === effective) return block()
    val batch = runCatching { BatchSession(effective, CodeScope.open(effective)) }.getOrNull() ?: return block()
    activeBatch.set(batch)
    return try { block() } finally {
        activeBatch.set(previous)
        batch.close()
    }
}

private fun resolveWithScope(scope: CodeScope, owner: Class<*>, kind: MemberKind, hierarchy: Hierarchy, query: MemberQuery): Member? {
    val result = scope.resolveRaw(query.toSpec(owner, kind, hierarchy))
    if (result.status() !in acceptedStatuses) return null
    return result.members().firstOrNull { query.accepts(it) }
}

private fun Class<*>.firstMember(kind: MemberKind, hierarchy: Hierarchy, query: MemberQuery): Member? {
    val cacheKey = query.cacheKeyOrNull(this, kind, hierarchy)
    if (cacheKey != null) {
        memberHitCache[cacheKey]?.let { return it }
        if (cacheKey in memberMissCache) return null
    }
    var threw = false
    val resolved = try {
        val loader = classLoader ?: ClassLoader.getSystemClassLoader()
        val existing = activeBatch.get()
        if (existing != null && existing.loader === loader) {
            resolveWithScope(existing.scope, this, kind, hierarchy, query)
        } else {
            CodeScope.open(loader).use { resolveWithScope(it, this, kind, hierarchy, query) }
        }
    } catch (_: Throwable) {
        threw = true
        null
    }
    if (cacheKey != null) {
        if (resolved != null) memberHitCache[cacheKey] = resolved
        else if (!threw) memberMissCache += cacheKey
    }
    return resolved
}

private fun hierarchyOf(superclasses: Boolean) = if (superclasses) Hierarchy.SUPERCLASSES else Hierarchy.DECLARED

internal fun Class<*>.findMethod(superclasses: Boolean = false, block: MemberQuery.() -> Unit = {}): Method? =
    firstMember(MemberKind.METHOD, hierarchyOf(superclasses), MemberQuery().apply(block)) as? Method

internal fun Class<*>.findConstructor(block: MemberQuery.() -> Unit = {}): Constructor<*>? =
    firstMember(MemberKind.CONSTRUCTOR, Hierarchy.DECLARED, MemberQuery().apply(block)) as? Constructor<*>

internal fun Class<*>.findField(superclasses: Boolean = false, block: MemberQuery.() -> Unit): Field? =
    firstMember(MemberKind.FIELD, hierarchyOf(superclasses), MemberQuery().apply(block)) as? Field

internal fun Class<*>.requireField(superclasses: Boolean = false, block: MemberQuery.() -> Unit): Field =
    findField(superclasses, block) ?: throw NoSuchFieldException("$name: field not found")

internal fun String.toClass(loader: ClassLoader? = null): Class<*> =
    Class.forName(this, false, loader ?: ClassLoader.getSystemClassLoader())

internal fun String.toClassOrNull(loader: ClassLoader? = null): Class<*>? =
    runCatching { toClass(loader) }.getOrNull()

/** 基本类型默认返回原始类型 (`int`/`boolean`), 避免 `getDeclaredMethod` 签名失配。 */
internal inline fun <reified T : Any> classOf(primitive: Boolean = true): Class<T> =
    (if (primitive) T::class.javaPrimitiveType else null) ?: T::class.java

internal fun <T : AccessibleObject> T.makeAccessible(): T = apply { try { isAccessible = true } catch (_: Throwable) {} }

internal inline fun <T : Any, reified V> Field.getValueFrom(instance: T?): V? = makeAccessible().get(instance) as? V

internal fun <T : Any> Field.setValueTo(instance: T?, value: Any?) { makeAccessible().set(instance, value) }
