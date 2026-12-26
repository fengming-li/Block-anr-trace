package com.anr.trace.utils

import com.anr.trace.AnrState
import com.anr.trace.BlockBatch
import com.anr.trace.ConfirmSource
import com.anr.trace.EventMeta
import com.anr.trace.ReportEvent
import com.anr.trace.SingleEventReport
import com.anr.trace.stack.BlockStackBuffer
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter

/** 仅调整落盘协议，不改变监听器和内存模型。Android 的反射字段顺序不保证与源码一致。 */
internal object ReportJsonAdapter : TypeAdapterFactory {
    override fun <T> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
        val batch = type.rawType == BlockBatch::class.java
        if (!batch && type.rawType != SingleEventReport::class.java) return null
        val delegate = gson.getDelegateAdapter(this, type)
        return object : TypeAdapter<T>() {
            override fun read(reader: JsonReader): T? {
                val tree = JsonParser.parseReader(reader)
                if (tree.isJsonObject) {
                    val root = tree.asJsonObject
                    root.get("meta")?.takeIf { it.isJsonObject }?.asJsonObject?.get("processName")
                        ?.let { root.add("processName", it) }
                    if (batch) {
                        if (root.get("reportKind")?.asString == "BLOCK_BATCH") {
                            root.addProperty("reportKind", AnrState.BLOCK.name)
                        }
                        if (!root.has("stackEncoding")) root.addProperty("stackEncoding", BlockStackBuffer.ENCODING)
                    } else if (root.get("queueDelay")?.isJsonObject == true) {
                        val event = root.getAsJsonArray("events")?.singleOrNull()?.asJsonObject
                        if (event?.get("confirmSource")?.asString == "QUEUE_DELAY") {
                            event.addProperty("confirmSource", ConfirmSource.NONE.name)
                        }
                    }
                }
                return delegate.fromJsonTree(tree)
            }

            override fun write(out: JsonWriter, value: T?) {
                if (value == null) {
                    out.nullValue()
                    return
                }
                fun field(name: String, data: Any?) {
                    if (data != null) gson.toJson(data, data.javaClass, out.name(name))
                }
                fun header(time: Long, meta: EventMeta, process: String, kind: String, events: List<ReportEvent>) {
                    out.name("createdWallTime").value(time)
                    // 只为小型 meta 创建树；大栈、样本和系统 trace 继续流式写出。
                    val info = gson.toJsonTree(meta).asJsonObject
                    info.addProperty("processName", process)
                    gson.toJson(info, out.name("meta"))
                    out.name("reportKind").value(kind)
                    field("events", events)
                }
                out.beginObject()
                when (value) {
                    is BlockBatch -> with(value) {
                        field("batchId", batchId)
                        header(createdWallTime, meta, processName, reportKind, events)
                        field("messages", messages)
                        field("currentMessages", currentMessages)
                        field("stackTable", stackTable)
                        field("samples", samples)
                        field("methodTraces", methodTraces)
                    }
                    is SingleEventReport -> with(value) {
                        header(createdWallTime, meta, processName, reportKind, events)
                        field("snapshots", snapshots)
                        field("signalEvidence", signalEvidence)
                        field("queueBlockEvidence", queueBlockEvidence)
                        field("systemAnrInfo", systemAnrInfo)
                        field("exitId", exitId)
                        field("collectedUptime", collectedUptime)
                        field("exitInfo", exitInfo)
                        field("trace", trace)
                        field("queueDelay", queueDelay)
                    }
                }
                out.endObject()
            }
        }
    }
}
