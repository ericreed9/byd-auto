package com.hubery.byd.auto.manager

import com.hubery.byd.auto.manager.DiagnosticReportManager.gzipBase64
import com.hubery.byd.auto.manager.DiagnosticReportManager.gzipBase64Bounded
import com.hubery.byd.auto.manager.DiagnosticReportManager.keepRecentLogcat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.Base64
import java.util.Calendar
import java.util.zip.GZIPInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DiagnosticReportManagerTest {

    private fun stamp(offsetMinutes: Long, nowMillis: Long): String {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMillis + offsetMinutes * 60_000L
        }
        return SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(cal.time)
    }

    @Test
    fun `keeps only lines inside recent window`() {
        val now = System.currentTimeMillis()
        val lines = listOf(
            "--------- beginning of main",
            "${stamp(-30, now)} 100 100 I Old: too old",
            "${stamp(-5, now)} 100 100 I Recent1: within window",
            "${stamp(-1, now)} 100 100 I Recent2: within window",
            "${stamp(0, now)} 100 100 I Recent3: now"
        )
        val result = keepRecentLogcat(lines, now, 10, 1024 * 1024)
        assertTrue(result.contains("beginning of main"))
        assertFalse(result.contains("too old"))
        assertTrue(result.contains("Recent1"))
        assertTrue(result.contains("Recent2"))
        assertTrue(result.contains("Recent3"))
    }

    @Test
    fun `keeps newest tail when exceeding byte budget`() {
        val now = System.currentTimeMillis()
        val lines = (0..30).map {
            "${stamp(-(30 - it).toLong(), now)} 100 100 I Line: entry_$it"
        }
        val result = keepRecentLogcat(lines, now, 10, 260)
        assertTrue(result.contains("truncated to tail"))
        assertFalse(result.contains("entry_0"))
        assertTrue(result.contains("entry_30"))
    }

    @Test
    fun `handles year rollover for december logs`() {
        val cal = Calendar.getInstance()
        cal.set(2026, Calendar.JANUARY, 1, 0, 5, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val now = cal.timeInMillis
        val lines = listOf(
            "12-31 23:58:00.000 100 100 I PrevYear: still recent",
            "12-30 23:58:00.000 100 100 I PrevYear: too old"
        )
        val result = keepRecentLogcat(lines, now, 10, 1024 * 1024)
        assertTrue(result.contains("still recent"))
        assertFalse(result.contains("too old"))
    }

    @Test
    fun `gzip base64 round trips`() {
        val original = "12-31 08:39:45.517 12915 14271 I Tag: hello 中文 日志\n".repeat(200)
        val encoded = gzipBase64(original)
        val restored = GZIPInputStream(
            ByteArrayInputStream(Base64.getDecoder().decode(encoded))
        ).bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertEquals(original, restored)
        assertTrue(encoded.length < original.length)
    }

    @Test
    fun `bounded gzip stays within char limit and decompresses`() {
        val original = (0..5000).joinToString("\n") { "line_$it some repetitive log content" }
        val encoded = gzipBase64Bounded(original, 4096)
        assertTrue(encoded.length <= 4096)
        val restored = GZIPInputStream(
            ByteArrayInputStream(Base64.getDecoder().decode(encoded))
        ).bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertTrue(restored.isNotEmpty())
        assertTrue(restored.contains("line_"))
    }
}
