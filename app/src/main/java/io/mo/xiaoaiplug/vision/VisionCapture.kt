package io.mo.xiaoaiplug.vision

import android.content.Context
import android.graphics.Bitmap
import androidx.core.graphics.get
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 截图 + 缩放 / 裁剪 / diff。
 *
 * 走 `su -c screencap`，所以**超级小爱本身要在 root 管理器里授权**（和 run_shell 同一个前提）。
 * 只在小爱进程里跑；模块 UI 进程不参与。
 */
class VisionCapture {
    private companion object {

        const val TAG = "XiaoAiVision"
        const val DEFAULT_MAX_EDGE = 1080
        const val DEFAULT_QUALITY = 70
    }

    data class Shot(
        val base64: String,
        val width: Int,
        val height: Int,
        val bytes: Int,
        val source: String,
        val elapsedMs: Long,
        val diffApplied: Boolean,
        val diffRect: String,
        val unchanged: Boolean = false
    )

    /** 上一张**完整**截图，只用于 diff；换新图时回收旧图。 */
    private var lastFull: Bitmap? = null

    @Synchronized
    fun capture(
        ctx: Context,
        region: String?,
        maxEdge: Int = DEFAULT_MAX_EDGE,
        quality: Int = DEFAULT_QUALITY,
        diff: Boolean = false
    ): Shot {
        val started = SystemClock.elapsedRealtime()
        val file = File.createTempFile("vision_", ".png", ctx.cacheDir)
        try {
            if (!screencap(file)) {
                error("截图失败：screencap 没有权限。请到 root 管理器里给超级小爱授权后再试。")
            }
            val full = BitmapFactory.decodeFile(file.absolutePath) ?: error("截图解码失败")
            val edge = maxEdge.coerceIn(320, 2400)
            val q = quality.coerceIn(30, 95)

            var crop: Bitmap? = null
            var diffApplied = false
            var diffRect = ""

            if (diff) {
                val prev = lastFull
                if (prev != null && prev.width == full.width && prev.height == full.height) {
                    val changed = changedRect(prev, full)
                    if (changed == null) {
                        remember(full)
                        return Shot(
                            "", 0, 0, 0, "root",
                            SystemClock.elapsedRealtime() - started,
                            true, "", unchanged = true
                        )
                    }
                    diffApplied = true
                    diffRect = "${changed.left},${changed.top},${changed.width()}x${changed.height()}"
                    crop = Bitmap.createBitmap(full, changed.left, changed.top, changed.width(), changed.height())
                }
            }
            if (crop == null) {
                val rect = parseRegion(region, full.width, full.height)
                if (rect != null) crop = Bitmap.createBitmap(full, rect.left, rect.top, rect.width(), rect.height())
            }

            // diff 比较完再换缓存：这一轮用的 prev 在上面已经读完了。
            remember(full)

            val base = crop ?: full
            val scaled = scale(base, edge)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, q, out)
            val bytes = out.toByteArray()
            val width = scaled.width
            val height = scaled.height
            if (scaled !== base) scaled.recycle()
            if (crop != null && crop !== full) crop.recycle()

            return Shot(
                base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                width = width,
                height = height,
                bytes = bytes.size,
                source = "root",
                elapsedMs = SystemClock.elapsedRealtime() - started,
                diffApplied = diffApplied,
                diffRect = diffRect
            )
        } finally {
            file.delete()
        }
    }

    /** 只保留一张完整的上一帧；旧的回收掉，避免连续截图把内存吃满。 */
    private fun remember(full: Bitmap) {
        val old = lastFull
        lastFull = full
        if (old !== full) old?.recycle()
    }

    private fun screencap(file: File): Boolean = try {
        val process = ProcessBuilder("su", "-c", "screencap -p ${shellQuote(file.absolutePath)}")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(12, TimeUnit.SECONDS)
        if (!finished) {
            process.destroy()
            false
        } else {
            process.exitValue() == 0 && file.length() > 0
        }
    } catch (t: Throwable) {
        Log.w(TAG, "screencap failed: $t")
        false
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun scale(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val ratio = maxEdge.toFloat() / longest
        val w = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val h = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, w, h, true)
    }

    private fun parseRegion(raw: String?, w: Int, h: Int): Rect? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size < 4) return null
        val x = parts[0].coerceIn(0, (w - 1).coerceAtLeast(0))
        val y = parts[1].coerceIn(0, (h - 1).coerceAtLeast(0))
        val rw = parts[2].coerceAtLeast(1)
        val rh = parts[3].coerceAtLeast(1)
        val right = (x + rw).coerceAtMost(w)
        val bottom = (y + rh).coerceAtMost(h)
        if (right <= x || bottom <= y) return null
        return Rect(x, y, right, bottom)
    }

    /**
     * 抽样找变化区域。返回 null = 两帧完全一样；否则返回带 24px 留白的包围盒。
     * 8px 步长的采样对界面变化足够敏感，又不会为了 diff 把 CPU 跑满。
     */
    private fun changedRect(prev: Bitmap, cur: Bitmap): Rect? {
        var left = cur.width
        var top = cur.height
        var right = -1
        var bottom = -1
        var y = 0
        while (y < cur.height) {
            var x = 0
            while (x < cur.width) {
                if (prev[x, y] != cur[x, y]) {
                    if (x < left) left = x
                    if (y < top) top = y
                    if (x > right) right = x
                    if (y > bottom) bottom = y
                }
                x += 8
            }
            y += 8
        }
        if (right < 0) return null
        val pad = 24
        return Rect(
            (left - pad).coerceAtLeast(0),
            (top - pad).coerceAtLeast(0),
            (right + pad + 1).coerceAtMost(cur.width),
            (bottom + pad + 1).coerceAtMost(cur.height)
        )
    }
}
