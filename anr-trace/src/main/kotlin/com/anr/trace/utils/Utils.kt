package com.anr.trace.utils

import com.anr.trace.AnrSnapshot
import com.anr.trace.stack.StackSample
import com.google.gson.ExclusionStrategy
import com.google.gson.FieldAttributes
import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken

fun Any?.toJson() = localGson.toJson(this).orEmpty()

/**
 * @param ignoreNull 忽略null的赋值，如果json中是null,这时不进行赋值，用定义的默认value
 */
inline fun <reified T> String.fromLocalJson(ignoreNull: Boolean = true): T? {
    return this.runCatching { getDefaultGson(ignoreNull).fromJson(this, T::class.java) }.getOrNull()
}

@JvmOverloads
fun <T> String?.fromLocalJson(clazz: Class<T>, ignoreNull: Boolean = true): T? {
    return this.orEmpty().runCatching { getDefaultGson(ignoreNull).fromJson(this, clazz) }.getOrNull()
}

inline fun <reified T> String.fromLocalJsonByType(ignoreNull: Boolean = true): T? {
    return this.runCatching { getDefaultGson(ignoreNull).fromJson<T>(this, object : TypeToken<T>() {}.type) }.getOrNull()
}

fun getDefaultGson(ignoreNull: Boolean = true) = if (ignoreNull) localNonNullGson else localGson

private val localGson by lazy { buildDefaultGson() }

/**
 * 忽略null的赋值，如果json中是null,这时不进行赋值，用定义的默认value
 */
// 本地适配器返回独立 Gson 实例，避免反射修改共享实例而影响普通 toJson 的行为。
private val localNonNullGson = buildDefaultGson().ignoreNullValue()


fun buildDefaultGson(action: GsonBuilder.() -> GsonBuilder = { this }) = GsonBuilder().setLenient()
    .serializeSpecialFloatingPointValues()
    .setDateFormat(DATE_FORMAT)
    // 只精简写出，读取旧文件仍保留显式编码和线程身份。
    .addSerializationExclusionStrategy(ReportWriteExclusions)
    .registerTypeAdapterFactory(ReportJsonAdapter)
    .registerTypeAdapterFactory(LegacySnapshotReader)
    // 使用公开注册 API，保留原工具的字符串转换行为，避免依赖宿主工具库及 Gson 内部类。
    .registerTypeAdapter(String::class.java, CustomStringAdapter())
    .run(action)
    .create()

private const val DATE_FORMAT = "yyyy-MM-dd'T'HH:mm:ssZ"

private object ReportWriteExclusions : ExclusionStrategy {
    override fun shouldSkipClass(clazz: Class<*>) = false

    override fun shouldSkipField(field: FieldAttributes) = when (field.declaringClass) {
        StackSample::class.java -> field.name == "tid" || field.name == "name"
        AnrSnapshot::class.java -> field.name == "stackEncoding"
        else -> false
    }
}
