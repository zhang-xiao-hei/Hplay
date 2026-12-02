package com.hpplay.carlife.audio

import android.util.Log

/**
 * PCM 播放队列：把"往 AudioTrack 里写"从收帧线程上挪走。
 *
 * 原来 `onAudioData` 直接在 USB 读线程里 `AudioTrack.write(阻塞)`。车机的音频 HAL 一旦
 * 排空慢（蓝牙占用、导航播报混音、系统音量调节），write 就会阻塞在读线程里 ——
 * 读线程停下来，USB bulk IN 端点不再被取走，视频帧随之积压/丢弃，
 * 用户看到的就是"声音卡 + 画面不刷新"同时发生，而链路本身是好的。
 *
 * 这里给每条音轨配一个独立线程 + 有上限的队列：队列满时丢最旧的数据（保 A/V 同步不雪崩），
 * 读线程只做一次入队，永不阻塞。
 */
internal class PcmSink(
    private val name: String,
    /** 队列能攒的字节上限，超过就丢最旧的块。 */
    private val maxBytes: Int,
    /** 真正写音轨的回调，只会在本 sink 的线程上执行。 */
    private val writer: (ByteArray) -> Int,
) {

    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0

    @Volatile
    private var running = true

    @Volatile
    var droppedBytes: Long = 0L
        private set

    @Volatile
    var writtenBytes: Long = 0L
        private set

    private val thread = Thread({ loop() }, name).apply {
        isDaemon = true
        start()
    }

    /** 入队一段 PCM；永不阻塞。 */
    fun submit(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        synchronized(lock) {
            if (!running) return
            if (pcm.size > maxBytes) {
                // 单块就超预算：直接丢，否则会把队列清空还塞不进去。
                droppedBytes += pcm.size
                return
            }
            while (queuedBytes + pcm.size > maxBytes && queue.isNotEmpty()) {
                val oldest = queue.removeFirst()
                queuedBytes -= oldest.size
                droppedBytes += oldest.size
            }
            queue.addLast(pcm)
            queuedBytes += pcm.size
            lock.notifyAll()
        }
    }

    /** 清空队列（切换音轨/重建格式时用），线程继续跑。 */
    fun flush() {
        synchronized(lock) {
            queue.clear()
            queuedBytes = 0
        }
    }

    fun pendingBytes(): Int = synchronized(lock) { queuedBytes }

    fun release() {
        synchronized(lock) {
            running = false
            queue.clear()
            queuedBytes = 0
            lock.notifyAll()
        }
        thread.interrupt()
    }

    private fun loop() {
        while (running) {
            val pcm = synchronized(lock) {
                while (running && queue.isEmpty()) {
                    try {
                        lock.wait(200)
                    } catch (_: InterruptedException) {
                        if (!running) return
                    }
                }
                if (!running) return
                queue.removeFirst().also { queuedBytes -= it.size }
            }
            val written = try {
                writer(pcm)
            } catch (error: Throwable) {
                Log.w(name, "write failed: ${error.javaClass.simpleName}: ${error.message}")
                -1
            }
            if (written > 0) writtenBytes += written
        }
    }
}
