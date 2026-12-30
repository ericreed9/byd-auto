package com.hubery.byd.auto.voice

import com.hubery.byd.auto.util.FileLogger
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断用：把 SDK 回调的麦克风 PCM 原始帧落盘成 WAV，用于确认车机音乐是
 * 「机内串音」还是「声学回声」。由设置界面的诊断开关（[startSession] 的 enabled 参数）显式控制，
 * 默认关闭；关闭时不产生任何文件与 IO。
 *
 * 输出与日志放在同一批目录（FileLogger.activeLogDirectories()），
 * 方便随日志一起拉取对照时间戳。
 */
class VoiceRecordDumpManager {

    private class DumpTarget(val file: File, val raf: RandomAccessFile) {
        var writtenBytes: Int = 0
    }

    private val targets = mutableListOf<DumpTarget>()

    @Synchronized
    fun startSession(enabled: Boolean) {
        finishSessionLocked()
        if (!enabled) {
            FileLogger.i(TAG, "Record dump disabled")
            return
        }
        val dirs = FileLogger.activeLogDirectories().filter { it.exists() || it.mkdirs() }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "mic_$stamp.wav"
        for (dir in dirs) {
            val file = File(dir, fileName)
            runCatching {
                val raf = RandomAccessFile(file, "rw")
                raf.setLength(0)
                writeWavHeader(raf, 0)
                targets.add(DumpTarget(file, raf))
                FileLogger.i(TAG, "DIAGNOSTIC RECORD DUMP ON: ${file.absolutePath} ($SAMPLE_RATE Hz mono 16bit)")
            }.onFailure { error ->
                FileLogger.e(TAG, "Failed to open diag wav: ${file.absolutePath}", error)
            }
        }
    }

    @Synchronized
    fun writeFrame(data: ByteArray, len: Int) {
        if (targets.isEmpty()) return
        val safeLen = len.coerceAtMost(data.size)
        if (safeLen <= 0) return
        val iterator = targets.iterator()
        while (iterator.hasNext()) {
            val target = iterator.next()
            if (target.writtenBytes + safeLen > MAX_BYTES) {
                iterator.remove()
                runCatching { target.raf.close() }
                continue
            }
            runCatching {
                target.raf.seek(HEADER_SIZE + target.writtenBytes.toLong())
                target.raf.write(data, 0, safeLen)
                target.writtenBytes += safeLen
            }.onFailure { error ->
                FileLogger.w(TAG, "Diag wav write failed: ${error.message}")
                iterator.remove()
                runCatching { target.raf.close() }
            }
        }
    }

    @Synchronized
    fun finishSession() {
        finishSessionLocked()
    }

    private fun finishSessionLocked() {
        if (targets.isEmpty()) return
        val snapshot = targets.toList()
        targets.clear()
        for (target in snapshot) {
            val size = target.writtenBytes
            runCatching {
                if (size >= 2) writeWavHeader(target.raf, size)
                target.raf.close()
                val durationSec = size / (SAMPLE_RATE * BYTES_PER_SAMPLE).toDouble()
                FileLogger.i(
                    TAG,
                    "DIAGNOSTIC RECORD DUMP SAVED: ${target.file.absolutePath} bytes=$size duration=${"%.1f".format(durationSec)}s"
                )
            }.onFailure { error ->
                FileLogger.w(TAG, "Diag wav finalize failed: ${error.message}")
                runCatching { target.raf.close() }
            }
        }
    }

    private fun writeWavHeader(raf: RandomAccessFile, dataBytes: Int) {
        raf.seek(0)
        raf.write(bytesOf("RIFF", 4))
        raf.write(intLe(36 + dataBytes))
        raf.write(bytesOf("WAVE", 4))
        raf.write(bytesOf("fmt ", 4))
        raf.write(intLe(16))                      // PCM fmt chunk size
        raf.write(shortLe(1))                     // PCM format
        raf.write(shortLe(CHANNELS))              // mono
        raf.write(intLe(SAMPLE_RATE))
        raf.write(intLe(SAMPLE_RATE * CHANNELS * BYTES_PER_SAMPLE)) // byte rate
        raf.write(shortLe(CHANNELS * BYTES_PER_SAMPLE))             // block align
        raf.write(shortLe(BITS_PER_SAMPLE * CHANNELS))
        raf.write(bytesOf("data", 4))
        raf.write(intLe(dataBytes))
    }

    private fun bytesOf(value: String, length: Int): ByteArray {
        val out = ByteArray(length)
        for (i in 0 until length) {
            out[i] = if (i < value.length) value[i].code.toByte() else 0
        }
        return out
    }

    private fun intLe(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte()
    )

    private fun shortLe(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte()
    )

    companion object {
        private const val TAG = "VoiceRecordDump"
        private const val SAMPLE_RATE = 16000
        private const val CHANNELS = 1
        private const val BITS_PER_SAMPLE = 16
        private const val BYTES_PER_SAMPLE = BITS_PER_SAMPLE / 8
        private const val HEADER_SIZE = 44
        // 上限约 60 秒 @16kHz mono 16bit，避免异常会话写满存储
        private const val MAX_BYTES = 16 * 2 * 60 * SAMPLE_RATE
    }
}
