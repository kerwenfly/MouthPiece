package com.rxz.bbtalkie

import kotlin.math.min

/**
 * IMA-ADPCM，与固件 esp_audio_codec 的 esp_adpcm 编解码逐位一致（aikiriao/IMA-ADPCM 的 WAV IMA-ADPCM 块格式）。
 *
 * 单声道块：505 样本 <-> 256 字节
 *   byte 0..1: 块首预测值 int16 小端（即块首样本）
 *   byte 2   : 步长索引 0..88（跨块延续，写入块头）
 *   byte 3   : 保留，必须为 0
 *   byte 4.. : 252 字节，每字节两个 4bit 码（低 4 位是前一个样本，高 4 位是后一个样本）
 */
object Adpcm {
    const val BLOCK_SAMPLES = 505
    const val BLOCK_BYTES = 256
    private const val HEADER_BYTES = 4

    private val STEPS = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41,
        45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209,
        230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876,
        963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749,
        3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630,
        9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
        27086, 29794, 32767
    )

    private val INDEX = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private fun clamp16(v: Int): Int = when {
        v > 32767 -> 32767
        v < -32768 -> -32768
        else -> v
    }

    /** 解码 256 字节块 -> 505 个 PCM16 样本 */
    fun decode(buf: ByteArray, offset: Int = 0, len: Int = buf.size - offset): ShortArray {
        if (len < HEADER_BYTES) return ShortArray(0)
        val samples = min(BLOCK_SAMPLES, (len - HEADER_BYTES) * 2 + 1)
        val out = ShortArray(samples)
        var pred = ((buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)).toShort().toInt()
        var idx = (buf[offset + 2].toInt() and 0xFF).coerceAtMost(88)
        out[0] = pred.toShort()
        for (i in 1 until samples) {
            val pos = offset + HEADER_BYTES + ((i - 1) shr 1)
            val b = buf[pos].toInt() and 0xFF
            val code = if (((i - 1) and 1) == 0) (b and 0x0F) else ((b shr 4) and 0x0F)
            val stepSize = STEPS[idx]
            val delta = code and 7
            val qdiff = (stepSize * ((delta shl 1) + 1)) shr 3
            pred = if ((code and 8) != 0) pred - qdiff else pred + qdiff
            pred = clamp16(pred)
            out[i] = pred.toShort()
            idx = (idx + INDEX[code]).coerceIn(0, 88)
        }
        return out
    }

    /**
     * 编码 505 个 PCM16 样本 -> 256 字节块。
     * @param idxIn 上一块返回的步长索引（首块传 0）
     * @return 本块结束时的步长索引，传给下一块
     */
    fun encode(pcm: ShortArray, idxIn: Int, out: ByteArray, outOffset: Int = 0): Int {
        require(pcm.size >= BLOCK_SAMPLES)
        require(out.size - outOffset >= BLOCK_BYTES)
        var prev = pcm[0].toInt()
        var idx = idxIn.coerceIn(0, 88)
        out[outOffset] = (prev and 0xFF).toByte()
        out[outOffset + 1] = ((prev shr 8) and 0xFF).toByte()
        out[outOffset + 2] = idx.toByte()
        out[outOffset + 3] = 0
        for (i in 1 until BLOCK_SAMPLES) {
            val stepSize = STEPS[idx]
            var diff = pcm[i] - prev
            val sign = diff < 0
            var diffAbs = if (sign) -diff else diff
            var nibble = min((diffAbs shl 2) / stepSize, 7)
            if (sign) nibble = nibble or 8
            val delta = nibble and 7
            val qdiff = (stepSize * ((delta shl 1) + 1)) shr 3
            prev = if (sign) prev - qdiff else prev + qdiff
            prev = clamp16(prev)
            idx = (idx + INDEX[nibble]).coerceIn(0, 88)

            val j = i - 1
            val pos = outOffset + HEADER_BYTES + (j shr 1)
            val cur = out[pos].toInt() and 0xFF
            out[pos] = if ((j and 1) == 0) {
                // 低 4 位先放（先解码）
                (cur and 0xF0 or (nibble and 0x0F)).toByte()
            } else {
                (cur and 0x0F or ((nibble and 0x0F) shl 4)).toByte()
            }
        }
        return idx
    }
}
