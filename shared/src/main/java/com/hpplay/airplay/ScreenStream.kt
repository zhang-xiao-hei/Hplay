package com.hpplay.airplay

import android.util.Log
import com.hpplay.media.MediaCodecSupport
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class VideoCodec { H264, H265 }

/**
 * Receives one CarPlay screen stream on a TCP data port.
 *
 * Each message is a 128-byte AirPlayScreenHeader followed by a body: a clear VideoConfig
 * (avcC/hvcC) or a ChaCha20-Poly1305 sealed VideoFrame. The key is the DataStream output key
 * and the per-frame nonce is an 8-byte little-endian counter.
 */
class ScreenStream(private val key: ByteArray) : Closeable {
    interface Listener {
        fun onCodec(codec: VideoCodec) {}
        fun onConfig(codecData: ByteArray) {}
        fun onFrame(naluBytes: ByteArray) {}
        /** A message in this stream could not be used; ask the phone for a fresh key frame. */
        fun onCorruptMessage(reason: String) {}
        fun onClosed(cause: Throwable?) {}
    }

    private var nalLengthSize = 4
    private val closed = AtomicBoolean(false)
    private val frameCounter = AtomicLong(0)
    private val firstFrameLogged = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var socket: Socket? = null
    private var thread: Thread? = null
    @Volatile private var listener: Listener = object : Listener {}

    fun listen(listener: Listener): Int {
        this.listener = listener
        val bound = ServerSocket()
        bound.reuseAddress = true
        bound.bind(InetSocketAddress(InetAddress.getByName("::"), 0))
        server = bound
        thread = Thread({ accept(bound) }, "airplay-screen").apply { isDaemon = true; start() }
        return bound.localPort
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        safeClose(socket)
        safeClose(server)
        thread?.interrupt()
    }

    private fun accept(bound: ServerSocket) {
        try {
            val accepted = bound.accept()
            socket = accepted
            run(accepted)
        } catch (error: Exception) {
            if (!closed.get()) listener.onClosed(error)
        }
    }

    private fun run(sock: Socket) {
        var failure: Throwable? = null
        try {
            val input = sock.getInputStream()
            while (!closed.get()) {
                val header = readFully(input, HEADER_LEN) ?: break
                val bodySize = readU32Le(header, 0)
                if (bodySize < 0 || bodySize > MAX_BODY) break
                val body = readFully(input, bodySize) ?: break
                onMessage(header, body)
            }
        } catch (error: Exception) {
            failure = error
        } finally {
            if (socket === sock) socket = null
            safeClose(sock)
            if (!closed.get()) listener.onClosed(failure)
        }
    }

    private fun onMessage(header: ByteArray, body: ByteArray) {
        when (header[OPCODE_OFFSET].toInt() and 0xff) {
            OP_VIDEO_FRAME -> {
                // The nonce is a running counter, so it must advance for every sealed frame even
                // when one of them cannot be opened. Otherwise a single damaged frame makes every
                // following frame decrypt to garbage.
                val counter = frameCounter.getAndIncrement()
                val payload = try {
                    if (body.size >= ScreenCodec.TAG_SIZE) {
                        ScreenCodec.decryptFrame(key, counter, header, body)
                    } else {
                        body
                    }
                } catch (error: Exception) {
                    // One bad frame must not end the whole session: the phone keeps sending the
                    // GOP, and a single key-frame request restores the picture.
                    Log.w(TAG, "video frame dropped sealed=${body.size} reason=${error.message}")
                    listener.onCorruptMessage("frame decrypt failed")
                    return
                }
                if (firstFrameLogged.compareAndSet(false, true)) {
                    Log.i(
                        TAG,
                        "video first decrypted frame sealed=${body.size} plain=${payload.size} " +
                            "head=${payload.hexPrefix(16)}",
                    )
                }
                try {
                    listener.onFrame(ScreenCodec.lengthPrefixedToAnnexB(payload, nalLengthSize))
                } catch (error: Exception) {
                    // A decoder-side problem is recovered by the video pipeline itself; tearing the
                    // CarPlay session down over it is what turns a hiccup into a disconnect.
                    Log.e(TAG, "video frame could not be handed to the decoder", error)
                    listener.onCorruptMessage("frame delivery failed")
                }
            }
            OP_VIDEO_CONFIG -> {
                try {
                    val (codec, codecData) = ScreenCodec.detectConfig(body)
                    Log.i(TAG, "video codec config codec=$codec body=${body.size} data=${codecData.size}")
                    val lengthOffset = if (codec == VideoCodec.H265) 21 else 4
                    require(codecData.size > lengthOffset) { "Truncated video configuration" }
                    nalLengthSize = (codecData[lengthOffset].toInt() and 3) + 1
                    require(nalLengthSize != 3) { "Reserved NAL length size" }
                    listener.onCodec(codec)
                    listener.onConfig(codecData)
                } catch (error: Exception) {
                    // A malformed config used to propagate out of the socket loop and close the
                    // session. Keep the stream alive and let the next config/key frame fix it.
                    Log.w(TAG, "video config dropped body=${body.size} reason=${error.message}")
                    listener.onCorruptMessage("config parse failed")
                }
            }
        }
    }

    private fun readFully(input: InputStream, length: Int): ByteArray? {
        if (length < 0) return null
        val output = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(output, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return output
    }

    private companion object {
        const val TAG = "hplay-usb"
        const val HEADER_LEN = 128
        const val OPCODE_OFFSET = 4
        const val OP_VIDEO_FRAME = 0
        const val OP_VIDEO_CONFIG = 1
        const val MAX_BODY = 8 * 1024 * 1024
    }
}

private fun ByteArray.hexPrefix(length: Int): String =
    take(length).joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** Extracts the avcC/hvcC codec-data record from a VideoConfig payload. */
object ScreenCodec {
    fun decryptFrame(key: ByteArray, counter: Long, header: ByteArray, body: ByteArray): ByteArray =
        if (body.size < TAG_SIZE) body
        else AirPlayCrypto.chachaOpen(key, AirPlayCrypto.nonce64(counter), body, header)

    /** The wire format is length-prefixed, even when its first length happens to be one. */
    fun lengthPrefixedToAnnexB(payload: ByteArray, lengthSize: Int = 4): ByteArray {
        val converted = MediaCodecSupport.toAnnexB(payload, lengthSize, allowAnnexB = false)
        if (converted.size == payload.size) {
            converted.copyInto(payload)
            return payload
        }
        return converted
    }

    fun detectConfig(payload: ByteArray): Pair<VideoCodec, ByteArray> {
        for (index in 4..payload.size - 4) {
            val fourcc = String(payload, index, 4, Charsets.US_ASCII)
            when (fourcc) {
                "hvcC" -> return VideoCodec.H265 to payload.copyOfRange(index + 4, payload.size)
                "avcC" -> return VideoCodec.H264 to payload.copyOfRange(index + 4, payload.size)
            }
        }
        return if (looksLikeAvcC(payload)) VideoCodec.H264 to payload else VideoCodec.H265 to payload
    }

    private fun looksLikeAvcC(payload: ByteArray): Boolean {
        if (payload.size < 9) return false
        if ((payload[5].toInt() and 0x1f) < 1) return false
        val spsLength = readU16Be(payload, 6)
        if (8 + spsLength > payload.size) return false
        return (payload[8].toInt() and 0x1f) == 7
    }

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    const val TAG_SIZE = 16
}

private fun readU32Le(source: ByteArray, offset: Int): Int =
    (source[offset].toInt() and 0xff) or
        ((source[offset + 1].toInt() and 0xff) shl 8) or
        ((source[offset + 2].toInt() and 0xff) shl 16) or
        ((source[offset + 3].toInt() and 0xff) shl 24)
