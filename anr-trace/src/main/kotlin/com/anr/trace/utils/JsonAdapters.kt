package com.anr.trace.utils

import com.anr.trace.AnrSnapshot
import com.anr.trace.ThreadSnapshot
import com.anr.trace.stack.BlockStackBuffer
import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter

/** 保留原工具对字符串字段的兼容：布尔和数字转文本，对象及数组保留 JSON 文本。 */
internal class CustomStringAdapter : TypeAdapter<String>() {
    override fun read(reader: JsonReader): String? = when (reader.peek()) {
        JsonToken.NULL -> {
            reader.nextNull()
            null
        }
        JsonToken.BEGIN_OBJECT, JsonToken.BEGIN_ARRAY -> JsonParser.parseReader(reader).toString()
        JsonToken.BOOLEAN -> reader.nextBoolean().toString()
        else -> reader.nextString()
    }

    override fun write(writer: JsonWriter, value: String?) {
        writer.value(value)
    }
}

/** 使用公开适配器 API 忽略 null 赋值，避免复制宿主对 Gson 内部反射工厂的修改。 */
internal fun Gson.ignoreNullValue(): Gson = newBuilder()
    .registerTypeAdapterFactory(IgnoreNullValueAdapterFactory)
    .create()

private object IgnoreNullValueAdapterFactory : TypeAdapterFactory {
    override fun <T> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
        val raw = type.rawType
        // 字符串中的对象文本应原样保留；基础值和 JsonElement 也不需要处理默认字段。
        if (raw.isPrimitive || raw.isEnum || raw == String::class.java ||
            JsonElement::class.java.isAssignableFrom(raw)
        ) return null

        val delegate = gson.getDelegateAdapter(this, type)
        return object : TypeAdapter<T>() {
            override fun read(reader: JsonReader): T? {
                val tree = JsonParser.parseReader(reader)
                // 只处理本层 null，嵌套字段交给各自适配器，避免篡改字符串字段中的结构化文本。
                tree.removeNullValues()
                return delegate.fromJsonTree(tree)
            }

            override fun write(writer: JsonWriter, value: T?) {
                delegate.write(writer, value)
            }
        }
    }
}

private fun JsonElement.removeNullValues() {
    when {
        isJsonObject -> {
            val iterator = asJsonObject.entrySet().iterator()
            while (iterator.hasNext()) {
                val value = iterator.next().value
                if (value.isJsonNull) iterator.remove()
            }
        }
        isJsonArray -> {
            val iterator = asJsonArray.iterator()
            while (iterator.hasNext()) {
                val value = iterator.next()
                if (value.isJsonNull) iterator.remove()
            }
        }
    }
}

// 仅在读取旧版 JSON 时转换原始线程列表，采集和写盘始终使用字典。
internal object LegacySnapshotReader : TypeAdapterFactory {
    override fun <T> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
        if (type.rawType != AnrSnapshot::class.java) return null
        val delegate = gson.getDelegateAdapter(this, type)
        return object : TypeAdapter<T>() {
            override fun read(reader: JsonReader): T? {
                val tree = JsonParser.parseReader(reader)
                if (!tree.isJsonObject) return delegate.fromJsonTree(tree)
                val fields = tree.asJsonObject
                // 旧版未编码快照也可能带两个空数组，显式 null 与缺省编码一样处理。
                if (fields.get("stackEncoding")?.isJsonNull == true) fields.remove("stackEncoding")
                val snapshot = delegate.fromJsonTree(tree) ?: return null
                if (snapshot !is AnrSnapshot || fields.has("stackEncoding") ||
                    snapshot.stackTable.isNotEmpty() || snapshot.samples.isNotEmpty()
                ) return snapshot
                val raw = fields.get("threads")?.takeIf { it.isJsonArray } ?: return snapshot
                val buffer = BlockStackBuffer()
                for (item in raw.asJsonArray) {
                    if (!item.isJsonNull) buffer.add(gson.fromJson(item, ThreadSnapshot::class.java))
                }
                // 工厂只接受 AnrSnapshot，转换后仍保持同一运行时类型。
                @Suppress("UNCHECKED_CAST")
                return buffer.snapshot(snapshot) as T
            }

            override fun write(writer: JsonWriter, value: T?) = delegate.write(writer, value)
        }
    }
}
