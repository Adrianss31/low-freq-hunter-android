package io.github.adrianss31.lowfreqhunter.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ring buffer circolare di PCM float per il pre-roll delle clip: conserva gli
 * ultimi [capacity] campioni così all'apertura di un evento (dopo minOnS) la
 * clip WAV include anche lo spunto di accensione.
 */
class PcmRingBuffer(private val capacity: Int) {
    private val buf = FloatArray(capacity.coerceAtLeast(1))
    private var head = 0
    private var filled = 0

    @Synchronized
    fun push(pcm: FloatArray, n: Int) {
        val count = minOf(n, pcm.size)
        if (count <= 0) return
        if (count >= buf.size) {
            System.arraycopy(pcm, count - buf.size, buf, 0, buf.size)
            head = 0
            filled = buf.size
            return
        }
        val first = minOf(count, buf.size - head)
        System.arraycopy(pcm, 0, buf, head, first)
        val rem = count - first
        if (rem > 0) System.arraycopy(pcm, first, buf, 0, rem)
        head = (head + count) % buf.size
        filled = minOf(buf.size, filled + count)
    }

    @Synchronized
    fun snapshot(): FloatArray {
        val out = FloatArray(filled)
        if (filled == 0) return out
        val start = (head - filled + buf.size) % buf.size
        val first = minOf(filled, buf.size - start)
        System.arraycopy(buf, start, out, 0, first)
        val rem = filled - first
        if (rem > 0) System.arraycopy(buf, 0, out, first, rem)
        return out
    }

    @Synchronized
    fun clear() {
        head = 0
        filled = 0
    }
}

/**
 * Scrive una clip WAV 16-bit mono dal PCM float della cattura in corso.
 * WAV invece di AAC: nessun codec, nessun secondo handle sul microfono,
 * riproducibile ovunque (~1.9 MB per 20 s a 48 kHz).
 */
class ClipWriter(private val file: File, private val sampleRate: Int, private val maxSeconds: Int) {

    private var raf: RandomAccessFile? = null
    private var written = 0
    private val maxBytes = sampleRate * 2 * maxSeconds

    val isOpen: Boolean get() = raf != null
    val isFull: Boolean get() = written >= maxBytes

    fun open() {
        val f = RandomAccessFile(file, "rw")
        f.setLength(0)
        f.write(ByteArray(44)) // header scritto alla chiusura
        raf = f
        written = 0
    }

    @Synchronized
    fun append(pcm: FloatArray, n: Int) {
        val f = raf ?: return
        if (written >= maxBytes) return
        val count = minOf(n, (maxBytes - written) / 2)
        val buf = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val v = (pcm[i] * 32767f).toInt().coerceIn(-32768, 32767)
            buf.putShort(v.toShort())
        }
        f.write(buf.array())
        written += count * 2
    }

    @Synchronized
    fun close() {
        val f = raf ?: return
        raf = null
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray())
        header.putInt(36 + written)
        header.put("WAVE".toByteArray())
        header.put("fmt ".toByteArray())
        header.putInt(16)
        header.putShort(1)                       // PCM
        header.putShort(1)                       // mono
        header.putInt(sampleRate)
        header.putInt(sampleRate * 2)            // byte rate
        header.putShort(2)                       // block align
        header.putShort(16)                      // bit depth
        header.put("data".toByteArray())
        header.putInt(written)
        f.seek(0)
        f.write(header.array())
        f.close()
    }
}
