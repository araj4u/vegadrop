package com.swiftdrop.app.server

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object UploadHardening {
    private val WINDOWS_RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    )

    private const val FREE_SPACE_MARGIN_BYTES = 16L * 1024L * 1024L

    /**
     * Strictly sanitizes X-File-Name:
     * - URL-decodes once
     * - Rejects raw or decoded ".." traversal, NUL, or control chars
     * - Strips path separators (/ and \) so sender never picks destination folder
     * - Rejects ".", "..", empty names, and Windows reserved device names
     * - Caps UTF-8 byte length to 255
     */
    fun sanitizeFileName(rawHeader: String?): String? {
        if (rawHeader.isNullOrBlank()) return null
        if (rawHeader.contains('\u0000') || rawHeader.contains("..")) return null
        val decoded = runCatching { URLDecoder.decode(rawHeader, StandardCharsets.UTF_8.name()) }
            .getOrNull() ?: return null
        if (decoded.contains('\u0000') || decoded.contains("..")) return null
        for (ch in decoded) {
            if (ch.code < 0x20 || ch.code == 0x7F) return null
        }
        val base = decoded.substringAfterLast('/').substringAfterLast('\\')
            .trim()
            .trimEnd('.', ' ')
        if (base.isEmpty() || base == "." || base == "..") return null

        val stem = base.substringBefore('.').uppercase(Locale.US)
        if (stem in WINDOWS_RESERVED_NAMES) return null

        val utf8 = base.toByteArray(StandardCharsets.UTF_8)
        if (utf8.size > 255) return null
        return base
    }

    /**
     * Overflow-safe validation of X-Chunk-Offset + X-File-Size <= X-Total-Size.
     */
    fun validateChunkBounds(offset: Long?, partLength: Long?, totalSize: Long?): Boolean {
        if (offset == null || partLength == null || totalSize == null) return false
        if (offset < 0L || partLength < 0L || totalSize < 0L) return false
        if (offset > totalSize) return false
        if (partLength > totalSize - offset) return false
        return true
    }

    fun hasEnoughDiskSpace(context: Context, requiredBytes: Long): Boolean {
        if (requiredBytes <= 0L) return true
        val dir = runCatching {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }.getOrNull()?.takeIf { it.exists() } ?: context.filesDir
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            val avail = stat.availableBytes
            avail >= requiredBytes + FREE_SPACE_MARGIN_BYTES
        }.getOrDefault(true)
    }
}

class IpRateLimiter(
    private val maxFailures: Int = 10,
    private val windowMs: Long = 30_000L,
    private val blockDurationMs: Long = 30_000L
) {
    private data class Entry(
        var windowStartMs: Long = 0L,
        var count: Int = 0,
        var blockedUntilMs: Long = 0L
    )

    private val map = ConcurrentHashMap<String, Entry>()

    fun isBlocked(ip: String): Boolean {
        if (ip.isBlank()) return false
        val now = System.currentTimeMillis()
        val entry = map[ip] ?: return false
        return now < entry.blockedUntilMs
    }

    fun recordFailure(ip: String) {
        if (ip.isBlank()) return
        val now = System.currentTimeMillis()
        map.compute(ip) { _, existing ->
            val e = existing ?: Entry(windowStartMs = now)
            if (now - e.windowStartMs > windowMs) {
                e.windowStartMs = now
                e.count = 1
            } else {
                e.count += 1
            }
            if (e.count >= maxFailures) {
                e.blockedUntilMs = now + blockDurationMs
            }
            e
        }
    }

    fun recordSuccess(ip: String) {
        if (ip.isNotBlank()) map.remove(ip)
    }
}
