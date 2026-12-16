package io.github.stopthinkingman.kirok.data.backup

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Row codec. Inside the backup every row is a JSON object of column → native SQLite value (integers for booleans),
 * exactly what `SELECT *` returns, so child and global tables need no per-table code. Recordings and folders, which the
 * restore rules reason about, convert to their Room entity through the entity's serializer (property = column name).
 */
object BackupRows {
    private val json = BackupFormat.json

    fun toJson(row: SqlRow): JsonObject = JsonObject(row.mapValues { (_, v) -> valueToJson(v) })

    fun valueToJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(if (v) 1L else 0L)
        is Int -> JsonPrimitive(v.toLong())
        is Long -> JsonPrimitive(v)
        is Double -> JsonPrimitive(v)
        is Float -> JsonPrimitive(v.toDouble())
        is Number -> JsonPrimitive(v.toLong())
        is ByteArray -> JsonNull // no BLOB columns in the schema
        else -> JsonPrimitive(v.toString())
    }

    /** JSON value → SQLite bind value. Strings stay strings; integral numbers → Long; true/false → 1/0. */
    fun jsonToValue(e: JsonElement?): Any? {
        val p = e as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        if (p.isString) return p.content
        p.booleanOrNull?.let { return if (it) 1L else 0L }
        p.longOrNull?.let { return it }
        p.doubleOrNull?.let { return it }
        return p.contentOrNull
    }

    fun toSql(o: JsonObject, columns: Collection<String>? = null): SqlRow =
        (columns ?: o.keys).filter { it in o }.associateWithTo(LinkedHashMap()) { jsonToValue(o[it]) }

    // ---- entity bridge

    private fun <T> decode(ser: KSerializer<T>, o: JsonObject): T {
        val d = ser.descriptor
        val fixed = LinkedHashMap<String, JsonElement>(o.size)
        for ((k, v) in o) {
            val i = d.getElementIndex(k)
            if (i < 0) continue
            val kind = d.getElementDescriptor(i).kind
            fixed[k] = if (kind == PrimitiveKind.BOOLEAN && v is JsonPrimitive && !v.isString && v !is JsonNull) {
                JsonPrimitive((v.longOrNull ?: (if (v.booleanOrNull == true) 1L else 0L)) != 0L)
            } else v
        }
        return json.decodeFromJsonElement(ser, JsonObject(fixed))
    }

    private fun <T> encode(ser: KSerializer<T>, value: T): JsonObject {
        val o = json.encodeToJsonElement(ser, value) as JsonObject
        val d = ser.descriptor
        // explicitNulls = false drops nulls: put every column back so a row always carries all of them.
        val out = LinkedHashMap<String, JsonElement>()
        for (i in 0 until d.elementsCount) {
            val name = d.getElementName(i)
            val v = o[name] ?: JsonNull
            out[name] = if (v is JsonPrimitive && !v.isString && v.booleanOrNull != null) JsonPrimitive(if (v.booleanOrNull == true) 1L else 0L) else v
        }
        return JsonObject(out)
    }

    fun recording(o: JsonObject): RecordingEntity = decode(RecordingEntity.serializer(), o)
    fun recordingJson(e: RecordingEntity): JsonObject = encode(RecordingEntity.serializer(), e)
    fun source(o: JsonObject): WatchSourceEntity = decode(WatchSourceEntity.serializer(), o)
    fun sourceJson(e: WatchSourceEntity): JsonObject = encode(WatchSourceEntity.serializer(), e)

    fun columnsOf(ser: KSerializer<*>): List<String> = (0 until ser.descriptor.elementsCount).map { ser.descriptor.getElementName(it) }

    val RECORDING_COLUMNS: List<String> by lazy { columnsOf(RecordingEntity.serializer()) }
    val SOURCE_COLUMNS: List<String> by lazy { columnsOf(WatchSourceEntity.serializer()) }

    fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
    fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    fun JsonObject.with(vararg pairs: Pair<String, Any?>): JsonObject {
        val m = LinkedHashMap(this)
        for ((k, v) in pairs) m[k] = valueToJson(v)
        return JsonObject(m)
    }

    fun JsonObject.without(keys: Collection<String>): JsonObject = JsonObject(filterKeys { it !in keys })
}
