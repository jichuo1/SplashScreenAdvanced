package com.SplashScreenAdvanced.xposedmodule.utils.sr

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** 离线超分缓存的落盘层（原子 .tmp 重命名 + 无损 WebP + 内存索引缓存）。 */
internal object IconCacheStore {

    private const val DIR_NAME = "sr_cache"
    private const val INDEX_NAME = "sr_index.json"
    internal const val CURRENT_VERSION = 2

    @Serializable
    data class Variant(val size: Int, val file: String)

    @Serializable
    data class Entry(
        val file: String,
        val versionCode: Long = 0L,
        val lastUpdateTime: Long = 0L,
        val targetSize: Int = 0,
        val createdAt: Long = 0L,
        val variants: List<Variant> = emptyList(),
        val strokeStripped: Boolean = false,
    ) {
        fun allFiles(): List<String> = (variants.map { it.file } + file).distinct()

        fun fileFor(requestSize: Int): String? {
            variants.firstOrNull { it.size == requestSize }?.let { return it.file }
            variants.filter { it.size > requestSize }.minByOrNull { it.size }?.let { return it.file }
            return if (targetSize == requestSize) file else null
        }
    }

    @Serializable
    data class Index(
        val version: Int = CURRENT_VERSION,
        val entries: Map<String, Entry> = emptyMap(),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private val indexLock = Any()
    private val tmpSeq = AtomicLong(0L)

    @Volatile
    private var indexCache: Index? = null

    private fun cacheDir(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { mkdirs() }

    private fun indexFile(context: Context): File = File(context.filesDir, INDEX_NAME)

    fun fileFor(context: Context, name: String): File = File(cacheDir(context), name)

    fun cacheFiles(context: Context): List<File> =
        cacheDir(context).listFiles()?.toList() ?: emptyList()

    fun readIndex(context: Context): Index {
        indexCache?.let { return it }
        return synchronized(indexLock) {
            indexCache?.let { return it }
            val f = indexFile(context)
            val loaded = if (!f.isFile) {
                Index()
            } else {
                val parsed = runCatching { json.decodeFromString(Index.serializer(), f.readText()) }.getOrNull()
                if (parsed != null && parsed.version == CURRENT_VERSION) {
                    parsed
                } else {
                    // 缓存 schema 升级或索引损坏：立即清理陈旧缓存文件避免孤儿堆积
                    try {
                        cacheDir(context).listFiles()?.forEach { it.delete() }
                        f.delete()
                    } catch (_: Throwable) {
                    }
                    Index()
                }
            }
            indexCache = loaded
            loaded
        }
    }

    private fun atomicWrite(target: File, writeTmp: (File) -> Unit): Boolean {
        val tmp = File(target.parentFile, "${target.name}.${tmpSeq.incrementAndGet()}.${System.nanoTime()}.tmp")
        return try {
            writeTmp(tmp)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            true
        } catch (_: Throwable) {
            try { tmp.delete() } catch (_: Throwable) {}
            false
        }
    }

    private fun writeIndexLocked(context: Context, index: Index): Boolean {
        val ok = atomicWrite(indexFile(context)) { it.writeText(json.encodeToString(Index.serializer(), index)) }
        if (ok) indexCache = index
        return ok
    }

    fun putFile(context: Context, name: String, data: ByteArray): Boolean =
        atomicWrite(fileFor(context, name)) { it.writeBytes(data) }

    fun putEntry(context: Context, pkg: String, entry: Entry): Boolean = synchronized(indexLock) {
        try {
            val index = readIndex(context)
            writeIndexLocked(context, index.copy(version = CURRENT_VERSION, entries = index.entries + (pkg to entry)))
        } catch (_: Throwable) {
            false
        }
    }

    fun remove(context: Context, pkg: String) = synchronized(indexLock) {
        try {
            val index = readIndex(context)
            index.entries[pkg]?.allFiles()?.forEach { fileFor(context, it).delete() }
            writeIndexLocked(context, index.copy(entries = index.entries - pkg))
        } catch (_: Throwable) {
        }
    }

    fun clear(context: Context) = synchronized(indexLock) {
        try {
            cacheDir(context).listFiles()?.forEach { it.delete() }
            indexFile(context).delete()
        } catch (_: Throwable) {
        }
        indexCache = Index()
    }

    fun totalBytes(context: Context): Long =
        cacheDir(context).listFiles()?.sumOf { it.length() } ?: 0L

    fun fileNameFor(pkg: String, size: Int, stamp: Long): String = "$pkg-$size-$stamp.webp"
}
