package com.anr.trace.stack

import com.anr.trace.ThreadSnapshot

internal fun resolveSamples(
    stackTable: List<StackTableEntry>,
    samples: List<StackSample>,
): List<ThreadSnapshot> {
    // 只回放采样现场，缺失的线程 ID 保持为 0，避免遍历方法窗口并复制样本。
    val entries = stackTable.associateBy { it.stackId }
    return object : AbstractList<ThreadSnapshot>() {
        override val size: Int get() = samples.size
        override fun get(index: Int): ThreadSnapshot {
            val sample = samples[index]
            return sample.resolve(requireNotNull(entries[sample.stackId]))
        }
    }
}
