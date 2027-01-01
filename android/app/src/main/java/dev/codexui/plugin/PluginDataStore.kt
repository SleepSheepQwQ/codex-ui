package dev.codexui.plugin

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.IdentityHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** taskId 为 null 时是插件共享空间，不会隐式回退到任一任务空间。 */
data class PluginDataScope(val pluginId: String, val taskId: String? = null)

data class PluginDataSnapshot(val revision: Long, val values: Map<String, JsonElement>)

data class PluginDataLimits(
    val maxValueBytes: Int = 64 * 1024,
    val maxScopeBytes: Int = 256 * 1024,
    val maxDocumentBytes: Int = 1024 * 1024,
    val maxKeysPerScope: Int = 256,
    val maxScopes: Int = 256,
    val maxDepth: Int = 32,
    val maxNodes: Int = 10_000,
) {
    init {
        require(listOf(maxValueBytes, maxScopeBytes, maxDocumentBytes, maxKeysPerScope,
            maxScopes, maxDepth, maxNodes).all { it > 0 }) { "存储容量限制必须为正数" }
    }
}

open class PluginDataException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

class PluginDataConflictException(val expectedRevision: Long, val actualRevision: Long) :
    PluginDataException("REVISION_CONFLICT", "插件数据版本冲突：预期 $expectedRevision，实际 $actualRevision")

/**
 * 单个 PluginDataStore 独占一个持久化目标。writeAtomic 必须同步完成；失败时抛异常，
 * 不得留下部分文档。这个接口不提供跨进程锁或多 Store 实例之间的 CAS。
 */
interface PluginDataPersistence {
    fun read(): String?
    fun writeAtomic(document: String)
}

/** 可复用同一 persistence 创建新的 Store，以测试进程重启后的加载。 */
class InMemoryPluginDataPersistence(initialDocument: String? = null) : PluginDataPersistence {
    private var document = initialDocument

    @Synchronized
    override fun read(): String? = document

    @Synchronized
    override fun writeAtomic(document: String) {
        this.document = document
    }
}

/**
 * minSdk 26 的 NIO 原子文件适配器，应放在应用私有 filesDir 中。
 * 临时兄弟文件先同步，再以 ATOMIC_MOVE 替换；不支持原子移动时显式失败而非降级。
 * rename 是最后一个可能失败的提交步骤，成功后不再做读回等可能造成模糊提交的操作。
 * 不承诺跨进程 CAS 或目录元数据的掉电耐久性。请通过 PluginDataStores 取得共享实例。
 */
class AtomicFilePluginDataPersistence(
    file: File,
    private val maxReadBytes: Int = PluginDataLimits().maxDocumentBytes,
) : PluginDataPersistence {
    private val baseFile = file.absoluteFile

    init {
        require(maxReadBytes > 0) { "文件读取容量限制必须为正数" }
    }

    override fun read(): String? {
        if (Files.notExists(baseFile.toPath())) return null
        // 文件损坏或被外部改大时，也不能在容量检查前一次性分配无界内存。
        val bytes = Files.newInputStream(baseFile.toPath()).use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (output.size() > maxReadBytes - count) throw IOException("插件数据文件读取容量超限")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
        // 非法 UTF-8 不能静默替换字符后被下一次事务覆盖。
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }

    override fun writeAtomic(document: String) {
        val bytes = document.toByteArray(Charsets.UTF_8)
        if (bytes.size > maxReadBytes) throw IOException("插件数据文件写入容量超限")
        val parent = baseFile.parentFile ?: error("插件数据文件缺少父目录")
        Files.createDirectories(parent.toPath())
        val temporary = File.createTempFile("plugin-${baseFile.name}.", ".tmp", parent)
        var moved = false
        try {
            FileOutputStream(temporary).use { stream ->
                stream.write(bytes)
                stream.fd.sync()
            }
            Files.move(temporary.toPath(), baseFile.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            moved = true
        } finally {
            // 仅清理本次创建的确切临时文件；清理失败不掩盖原始错误。
            if (!moved) runCatching { Files.deleteIfExists(temporary.toPath()) }
        }
    }
}

/** 进程内同一规范化绝对路径复用一个 Store；不保存 Activity 或其他 Context 引用。 */
object PluginDataStores {
    private val stores = mutableMapOf<String, PluginDataStore>()

    fun forApplication(context: Context): PluginDataStore = forFile(
        File(context.applicationContext.filesDir, "plugin-data.v1.json"),
    )

    @Synchronized
    fun forFile(file: File): PluginDataStore {
        // normalize 不访问磁盘，损坏/暂不可访问文件不能使宿主初始化失败。
        // 应用固定 filesDir 路径；不承诺识别调用方另外构造的符号链接别名。
        val normalized = file.toPath().toAbsolutePath().normalize()
        return stores.getOrPut(normalized.toString()) {
            PluginDataStore(AtomicFilePluginDataPersistence(normalized.toFile()))
        }
    }
}

/**
 * 插件数据的单进程、单实例同步事务存储。所有读写受同一把锁保护；多个键、revision
 * 和持久化文档在一次提交中更新，持久化成功前不会改变已提交状态。
 * 返回值和输入均深拷贝，调用方修改 Map/List 不会修改存储。
 */
class PluginDataStore(
    private val persistence: PluginDataPersistence = InMemoryPluginDataPersistence(),
    private val limits: PluginDataLimits = PluginDataLimits(),
) {
    private val lock = Any()
    // 损坏文件仅使插件数据操作失败，不应阻止宿主构造或普通聊天。
    private var committed: Map<PluginDataScope, PluginDataSnapshot>? = null

    private fun current(): Map<PluginDataScope, PluginDataSnapshot> =
        committed ?: load().also { committed = it }

    fun read(scope: PluginDataScope, key: String): JsonElement? = synchronized(lock) {
        validateScope(scope)
        validateKey(key)
        current()[scope]?.values?.get(key)?.let(::copyJson)
    }

    fun snapshot(scope: PluginDataScope): PluginDataSnapshot = synchronized(lock) {
        validateScope(scope)
        copySnapshot(current()[scope] ?: PluginDataSnapshot(0, emptyMap()))
    }

    /** 兼容 api.set 的单键便利操作；不会读取其他空间或跳过持久化。 */
    fun set(scope: PluginDataScope, key: String, value: JsonElement): PluginDataSnapshot = synchronized(lock) {
        val revision = current()[scope]?.revision ?: 0
        transact(scope, revision, mapOf(key to value))
    }

    /**
     * 不自动重试冲突。changes 与 removeKeys 不能含相同键；空事务也提交一个新 revision。
     * JSON null 是值，删除必须使用 removeKeys；不存在的键返回 Kotlin null。
     */
    fun transact(
        scope: PluginDataScope,
        expectedRevision: Long,
        changes: Map<String, JsonElement> = emptyMap(),
        removeKeys: Set<String> = emptySet(),
    ): PluginDataSnapshot = synchronized(lock) {
        validateScope(scope)
        if (expectedRevision !in 0..MAX_REVISION) invalid("INVALID_TRANSACTION", "预期版本无效")
        if (removeKeys.size > limits.maxKeysPerScope) invalid("CAPACITY_EXCEEDED", "事务删除键数量超限")
        changes.keys.forEach(::validateKey)
        removeKeys.forEach(::validateKey)
        if (changes.keys.any { it in removeKeys }) invalid("INVALID_TRANSACTION", "同一键不能同时更新和删除")
        val before = current()
        val previous = before[scope] ?: PluginDataSnapshot(0, emptyMap())
        if (previous.revision != expectedRevision) {
            throw PluginDataConflictException(expectedRevision, previous.revision)
        }
        if (previous.revision == MAX_REVISION) invalid("REVISION_EXHAUSTED", "插件数据版本已用尽")
        val values = previous.values.toMutableMap()
        removeKeys.forEach(values::remove)
        // 在深拷贝时检查深度/节点，不在不可信输入上直接递归序列化。
        changes.forEach { (key, value) -> values[key] = checkedJson(value, limits) }
        validateValues(values)
        val next = PluginDataSnapshot(previous.revision + 1, values)
        val candidate = before.toMutableMap().apply { put(scope, next) }
        if (candidate.size > limits.maxScopes) invalid("CAPACITY_EXCEEDED", "插件数据空间数量超限")
        val document = encode(candidate)
        if (utf8Size(document) > limits.maxDocumentBytes) invalid("CAPACITY_EXCEEDED", "插件数据总容量超限")
        try {
            persistence.writeAtomic(document)
        } catch (failure: Exception) {
            throw PluginDataException("PERSISTENCE_FAILED", "插件数据持久化失败，事务未提交", failure)
        }
        committed = candidate
        copySnapshot(next)
    }

    private fun load(): Map<PluginDataScope, PluginDataSnapshot> {
        val document = try {
            persistence.read()
        } catch (failure: Exception) {
            throw PluginDataException("PERSISTENCE_FAILED", "无法读取插件数据", failure)
        } ?: return emptyMap()
        try {
            if (utf8Size(document) > limits.maxDocumentBytes) error("插件数据总容量超限")
            checkDocumentDepth(document, limits.maxDepth)
            val root = Json.parseToJsonElement(document) as? JsonObject ?: error("根节点不是对象")
            val version = integer(root["version"]) ?: error("缺少格式版本")
            if (version != FORMAT_VERSION) {
                throw PluginDataException("UNSUPPORTED_VERSION", "不支持插件数据格式版本 $version，原文件未修改")
            }
            if (root.keys != setOf("version", "scopes")) error("根节点字段无效")
            val scopes = root["scopes"] as? JsonArray ?: error("缺少数据空间")
            if (scopes.size > limits.maxScopes) error("插件数据空间数量超限")
            val result = linkedMapOf<PluginDataScope, PluginDataSnapshot>()
            for (entry in scopes) {
                val item = entry as? JsonObject ?: error("数据空间不是对象")
                if (item.keys != setOf("pluginId", "taskId", "revision", "values")) error("数据空间字段无效")
                val pluginId = string(item["pluginId"]) ?: error("缺少插件 ID")
                val taskId = when (val task = item["taskId"]) {
                    JsonNull -> null
                    else -> string(task) ?: error("任务 ID 无效")
                }
                val scope = PluginDataScope(pluginId, taskId)
                validateScope(scope)
                if (scope in result) error("数据空间重复")
                val revision = integer(item["revision"]) ?: error("缺少数据版本")
                if (revision !in 0..MAX_REVISION) error("数据版本无效")
                val values = item["values"] as? JsonObject ?: error("数据值不是对象")
                val copied = validateValues(values)
                result[scope] = PluginDataSnapshot(revision, copied)
            }
            return result
        } catch (failure: Exception) {
            if (failure is PluginDataException && failure.code == "UNSUPPORTED_VERSION") throw failure
            throw PluginDataException("CORRUPT_DATA", "插件数据损坏，原文件未修改", failure)
        }
    }

    private fun validateValues(values: Map<String, JsonElement>): Map<String, JsonElement> {
        if (values.size > limits.maxKeysPerScope) invalid("CAPACITY_EXCEEDED", "插件数据键数量超限")
        values.forEach { (key, value) ->
            validateKey(key)
            if (utf8Size(value.toString()) > limits.maxValueBytes) invalid("CAPACITY_EXCEEDED", "插件数据单值容量超限")
        }
        val copied = checkedJson(JsonObject(values), limits) as JsonObject
        if (utf8Size(copied.toString()) > limits.maxScopeBytes) invalid("CAPACITY_EXCEEDED", "插件数据空间容量超限")
        return copied.toMap()
    }

    private fun encode(scopes: Map<PluginDataScope, PluginDataSnapshot>): String = JsonObject(
        mapOf(
            "version" to JsonPrimitive(FORMAT_VERSION),
            "scopes" to JsonArray(scopes.map { (scope, data) ->
                JsonObject(mapOf(
                    "pluginId" to JsonPrimitive(scope.pluginId),
                    "taskId" to (scope.taskId?.let(::JsonPrimitive) ?: JsonNull),
                    "revision" to JsonPrimitive(data.revision),
                    "values" to JsonObject(data.values),
                ))
            }),
        ),
    ).toString()

    private fun copySnapshot(value: PluginDataSnapshot) = PluginDataSnapshot(
        value.revision, value.values.mapValues { copyJson(it.value) },
    )

    companion object {
        const val MAX_REVISION = 9_007_199_254_740_991L
        private const val FORMAT_VERSION = 1L
    }
}

/** 解释器边界可使用的严格 JSON 转换；不接受宿主对象、循环、NaN 或 Infinity。 */
object PluginDataJson {
    fun fromAny(value: Any?, limits: PluginDataLimits = PluginDataLimits()): JsonElement {
        val seen = IdentityHashMap<Any, Boolean>()
        var nodes = 0
        fun convert(item: Any?, depth: Int): JsonElement {
            if (depth > limits.maxDepth || ++nodes > limits.maxNodes) invalid("CAPACITY_EXCEEDED", "JSON 结构超限")
            return when (item) {
                null -> JsonNull
                is JsonElement -> checkedJson(item, limits)
                is String -> JsonPrimitive(item)
                is Boolean -> JsonPrimitive(item)
                is Number -> {
                    val number = item.toDouble()
                    if (!number.isFinite()) invalid("INVALID_VALUE", "JSON 数字必须有限")
                    // 不接受自定义 Number 的任意 toString() 注入 JSON。
                    when (item) {
                        is Byte, is Short, is Int, is Long -> JsonPrimitive(item.toLong())
                        is Float, is Double -> JsonPrimitive(number)
                        else -> invalid("INVALID_VALUE", "不支持此 JSON 数字类型")
                    }
                }
                is Map<*, *> -> {
                    if (seen.put(item, true) != null) invalid("INVALID_VALUE", "JSON 不能包含循环引用")
                    try {
                        JsonObject(item.entries.associate { (key, child) ->
                            if (key !is String) invalid("INVALID_KEY", "JSON 对象键必须是字符串")
                            validateKey(key)
                            key to convert(child, depth + 1)
                        })
                    } finally {
                        seen.remove(item)
                    }
                }
                is List<*> -> {
                    if (seen.put(item, true) != null) invalid("INVALID_VALUE", "JSON 不能包含循环引用")
                    try {
                        JsonArray(item.map { convert(it, depth + 1) })
                    } finally {
                        seen.remove(item)
                    }
                }
                else -> invalid("INVALID_VALUE", "只能保存 JSON 数据")
            }
        }
        return checkedJson(convert(value, 0), limits)
    }

    /** 返回独立的普通 Map/List；字符串不会误转为布尔或数字。 */
    fun toAny(value: JsonElement): Any? = when (val copied = checkedJson(value, PluginDataLimits())) {
        JsonNull -> null
        is JsonPrimitive -> if (copied.isString) copied.content else
            copied.booleanOrNull ?: copied.longOrNull ?: copied.doubleOrNull
        is JsonArray -> copied.map(::toAny)
        is JsonObject -> copied.mapValues { toAny(it.value) }
    }
}

private fun validateScope(scope: PluginDataScope) {
    validateIdentifier(scope.pluginId, "INVALID_SCOPE")
    scope.taskId?.let { validateIdentifier(it, "INVALID_SCOPE") }
}

private fun validateIdentifier(value: String, code: String) {
    if (value.isEmpty() || value.length > 256 || value.trim() != value || value.any(Char::isISOControl)) {
        invalid(code, "ID 或键必须非空、不含边缘空白/控制字符且不超过 256 字符")
    }
}

private fun validateKey(key: String) {
    validateIdentifier(key, "INVALID_KEY")
    if (key.split('.', '/', '\\', '[', ']', '\'', '"').any { it in setOf("__proto__", "prototype", "constructor") }) {
        invalid("INVALID_KEY", "不允许原型相关数据键")
    }
}

private fun checkedJson(value: JsonElement, limits: PluginDataLimits): JsonElement {
    val seen = IdentityHashMap<JsonElement, Boolean>()
    var nodes = 0
    fun visit(item: JsonElement, depth: Int): JsonElement {
        if (depth > limits.maxDepth || ++nodes > limits.maxNodes) invalid("CAPACITY_EXCEEDED", "JSON 结构超限")
        return when (item) {
            JsonNull -> JsonNull
            is JsonPrimitive -> {
                if (!item.isString && item.booleanOrNull == null &&
                    (!item.content.matches(JSON_NUMBER) || item.doubleOrNull?.isFinite() != true)) {
                    invalid("INVALID_VALUE", "JSON 数字必须符合标准格式且有限")
                }
                // 复制 primitive 也不通过调用方可变集合保留任何别名。
                Json.parseToJsonElement(item.toString())
            }
            is JsonArray -> {
                if (seen.put(item, true) != null) invalid("INVALID_VALUE", "JSON 不能包含循环引用")
                try {
                    JsonArray(item.map { visit(it, depth + 1) })
                } finally {
                    seen.remove(item)
                }
            }
            is JsonObject -> {
                if (seen.put(item, true) != null) invalid("INVALID_VALUE", "JSON 不能包含循环引用")
                try {
                    JsonObject(item.mapValues { (key, child) ->
                        validateKey(key)
                        visit(child, depth + 1)
                    })
                } finally {
                    seen.remove(item)
                }
            }
        }
    }
    return visit(value, 0)
}

private fun copyJson(value: JsonElement): JsonElement = when (value) {
    JsonNull -> JsonNull
    is JsonPrimitive -> value // JsonPrimitive 本身不可变。
    is JsonArray -> JsonArray(value.map(::copyJson))
    is JsonObject -> JsonObject(value.mapValues { copyJson(it.value) })
}

private fun integer(value: JsonElement?): Long? = (value as? JsonPrimitive)
    ?.takeIf { !it.isString && it.content.matches(Regex("0|[1-9][0-9]*")) }?.longOrNull

private fun string(value: JsonElement?): String? = (value as? JsonPrimitive)?.takeIf { it.isString }?.content

private val JSON_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

/** 先限制词法嵌套，再调用 JSON 解析器，避免损坏文件以过深嵌套耗尽 JVM 栈。 */
private fun checkDocumentDepth(document: String, maxValueDepth: Int) {
    var quoted = false
    var escaped = false
    var depth = 0L
    for (char in document) {
        if (quoted) {
            when {
                escaped -> escaped = false
                char == '\\' -> escaped = true
                char == '"' -> quoted = false
            }
        } else {
            when (char) {
                '"' -> quoted = true
                '{', '[' -> {
                    depth++
                    // 根对象/scopes数组/空间对象/values对象共四层。
                    if (depth > maxValueDepth.toLong() + 4) error("JSON 嵌套超限")
                }
                '}', ']' -> depth--
            }
        }
    }
}

private fun utf8Size(value: String): Int = value.toByteArray(Charsets.UTF_8).size
private fun invalid(code: String, message: String): Nothing = throw PluginDataException(code, message)
