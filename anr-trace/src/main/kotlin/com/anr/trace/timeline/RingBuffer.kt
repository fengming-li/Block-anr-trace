package com.anr.trace.timeline

/**
 * 单写多读的定长环形缓冲。
 *
 * 设计约束（这些约束是正确性的前提，修改前请确认）：
 * 1. **单写者**：每个实例只允许一个固定线程调用 [write]，因此不需要写写互斥。
 *    主线程消息事件与 CheckTime 样本各自使用独立实例，避免跨线程写竞争。
 * 2. **条目不可变**：写入的对象写入后不得再修改，读线程拿到引用后即可安全使用。
 * 3. **无锁读**：[snapshot] 可在任意线程调用（ANR 现场由快照线程调用），不阻塞写入方。
 *    代价是可能读到正在被覆盖的槽位，此时按序号校验丢弃该条，宁可少一条也不给出错数据。
 *
 * 为什么不用加锁：ANR 现场的读取方与主线程写入方一旦互斥，就会把监控本身变成卡顿源；
 * 而 ANR 分析容忍极少量条目缺失，不容忍主线程被监控阻塞。
 *
 *
 * --- review
 * - 这个是不错的一个ringBUffer设计.
 */
internal class RingBuffer<T : Any>(val capacity: Int) {

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    private val slots = arrayOfNulls<Any>(capacity)

    /**
     * 已写入条目总数，单调递增，同时充当发布屏障。
     * 必须在数据写入槽位之后再更新，保证读线程看到 seq 时数据已可见。
     */
    @Volatile
    private var writeSeq: Long = 0L

    /** 因缓冲区覆盖而丢失的条目数，用于自监控判断数据完整性。 */
    @Volatile
    private var overwritten: Long = 0L

    /** 下一条将被分配的序号。 */
    val nextSeq: Long get() = writeSeq

    val droppedCount: Long get() = overwritten

    /**
     * 写入一条记录。仅允许固定的单一线程调用。
     *
     * 主线程路径上的方法，必须保持为常数时间且不做任何字符串操作。
     */
    fun write(item: T) {
        val seq = writeSeq
        val index = (seq % capacity).toInt()
        if (seq >= capacity) {
            overwritten++
        }
        slots[index] = item
        // volatile 写放在数据写入之后，构成 happens-before，读线程读到新 seq 时数据必定可见
        writeSeq = seq + 1
    }

    /**
     * 按写入顺序返回当前缓冲区内容。
     *
     * @param limit 最多返回多少条，取最近的若干条。
     */
    fun snapshot(limit: Int = capacity): List<T> {
        val end = writeSeq
        if (end == 0L) return emptyList()
        val available = minOf(end, capacity.toLong())
        val take = minOf(available, limit.toLong())
        val start = end - take
        val result = ArrayList<T>(take.toInt())
        var seq = start
        while (seq < end) {
            val item = slots[(seq % capacity).toInt()]
            // 覆盖校验：读取期间写指针若已推进超过一整圈，该槽位内容已非本序号所属，丢弃
            if (item != null && writeSeq - seq <= capacity) {
                @Suppress("UNCHECKED_CAST")
                result.add(item as T)
            }
            seq++
        }
        return result
    }

    /** 仅用于测试与重置场景，不在生产路径调用。 */
    fun clear() {
        for (i in slots.indices) {
            slots[i] = null
        }
        writeSeq = 0L
        overwritten = 0L
    }
}
