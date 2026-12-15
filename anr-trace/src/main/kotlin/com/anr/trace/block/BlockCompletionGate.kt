package com.anr.trace.block

/**
 * 仅由 anr-detector 访问；标记收口资格，不表示异步文件已经持久化成功。
 * Timeline 的消息 ID 在本检测器生命周期内单调递增，只需一个水位，不保留无限增长的 ID 集合。
 */
//read-避免ANR和消息恢复同时关闭一个文件.
internal class BlockCompletionGate {
    private var lastCompletedMessageId = 0L

    //消息一经收口过了.消息id自增的。
    fun isCompleted(messageId: Long): Boolean =
        messageId in 1..lastCompletedMessageId

    fun tryComplete(requestMessageId: Long, activeMessageId: Long): Boolean {
        // 迟到的 A 确认不能关闭 B，也不能把未知 ID 当作当前消息。
        if (requestMessageId <= 0L || requestMessageId != activeMessageId || isCompleted(requestMessageId)) {
            return false
        }
        // 必须在异步交接前占用输出资格，否则确认和恢复会在文件写完前重复提交。
        lastCompletedMessageId = requestMessageId
        return true
    }
}
