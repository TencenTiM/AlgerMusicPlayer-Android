package com.algermusic.player.ui.components

import android.graphics.Bitmap
import coil3.size.Size
import coil3.transform.Transformation

/**
 * 封面纯白扫描边自动裁切（Coil3 Transformation，对标 iOS v1.8.32）：
 * - 运行在 Coil 后台解码线程，固定 cacheKey 裁切结果直接进入内存/磁盘缓存，零主线程开销
 * - 单像素近白阈值：r >= 242 && g >= 242 && b >= 242 && a >= 250
 * - 单行/单列白边判定：纯白像素比例 >= 96%
 * - 四边单侧最大裁切比例：<= 8%
 * - 纯白极简封面保护：采样中心 80% 区域，若近白像素比例 >= 80% 则原样返回不裁切
 */
object TrimWhiteBorderTransformation : Transformation() {
    override val cacheKey: String = "alger_trim_white_border_v1"

    private const val WHITE_CHANNEL_MIN = 242
    private const val ALPHA_MIN = 250
    private const val LINE_WHITE_RATIO = 0.96f
    private const val MAX_TRIM_FRACTION = 0.08f
    private const val CENTER_PURE_WHITE_GUARD = 0.80f

    private fun isNearWhitePixel(argb: Int): Boolean {
        val a = (argb ushr 24) and 0xFF
        if (a < ALPHA_MIN) return false
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r >= WHITE_CHANNEL_MIN && g >= WHITE_CHANNEL_MIN && b >= WHITE_CHANNEL_MIN
    }

    /**
     * 纯像素计算核心（可供 JVM 单元测试直接验证）：
     * 返回 IntArray(4) = [left, top, rightExclusive, bottomExclusive]；无需裁切返回 null。
     */
    fun computeTrimBounds(width: Int, height: Int, pixels: IntArray): IntArray? {
        if (width < 24 || height < 24 || pixels.size < width * height) return null

        // 纯白极简封面保护：采样中心 80% 区域
        val cx0 = (width * 0.10f).toInt()
        val cx1 = (width * 0.90f).toInt().coerceAtLeast(cx0 + 1)
        val cy0 = (height * 0.10f).toInt()
        val cy1 = (height * 0.90f).toInt().coerceAtLeast(cy0 + 1)
        val stepX = ((cx1 - cx0) / 32).coerceAtLeast(1)
        val stepY = ((cy1 - cy0) / 32).coerceAtLeast(1)
        var centerSamples = 0
        var centerWhite = 0
        var y = cy0
        while (y < cy1) {
            val rowOff = y * width
            var x = cx0
            while (x < cx1) {
                centerSamples++
                if (isNearWhitePixel(pixels[rowOff + x])) centerWhite++
                x += stepX
            }
            y += stepY
        }
        if (centerSamples > 0 && (centerWhite.toFloat() / centerSamples.toFloat()) >= CENTER_PURE_WHITE_GUARD) {
            return null
        }

        val maxTrimY = (height * MAX_TRIM_FRACTION).toInt().coerceAtLeast(1)
        val maxTrimX = (width * MAX_TRIM_FRACTION).toInt().coerceAtLeast(1)
        val rowSampleStep = (width / 64).coerceAtLeast(1)
        val colSampleStep = (height / 64).coerceAtLeast(1)

        fun isRowWhite(row: Int): Boolean {
            val rowOff = row * width
            var total = 0
            var white = 0
            var x = 0
            while (x < width) {
                total++
                if (isNearWhitePixel(pixels[rowOff + x])) white++
                x += rowSampleStep
            }
            return total > 0 && (white.toFloat() / total.toFloat()) >= LINE_WHITE_RATIO
        }

        fun isColWhite(col: Int, topRow: Int, bottomRowExclusive: Int): Boolean {
            var total = 0
            var white = 0
            var r = topRow
            while (r < bottomRowExclusive) {
                total++
                if (isNearWhitePixel(pixels[r * width + col])) white++
                r += colSampleStep
            }
            return total > 0 && (white.toFloat() / total.toFloat()) >= LINE_WHITE_RATIO
        }

        var top = 0
        while (top < maxTrimY && isRowWhite(top)) top++

        var bottom = height
        while (height - bottom < maxTrimY && bottom > top + 16 && isRowWhite(bottom - 1)) bottom--

        var left = 0
        while (left < maxTrimX && isColWhite(left, top, bottom)) left++

        var right = width
        while (width - right < maxTrimX && right > left + 16 && isColWhite(right - 1, top, bottom)) right--

        if (left == 0 && top == 0 && right == width && bottom == height) return null
        val newW = right - left
        val newH = bottom - top
        if (newW < 16 || newH < 16) return null
        return intArrayOf(left, top, right, bottom)
    }

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val w = input.width
        val h = input.height
        if (w < 24 || h < 24) return input
        val work = if (input.config == Bitmap.Config.HARDWARE) {
            input.copy(Bitmap.Config.ARGB_8888, false) ?: return input
        } else {
            input
        }
        val pixels = IntArray(w * h)
        work.getPixels(pixels, 0, w, 0, 0, w, h)
        val bounds = computeTrimBounds(w, h, pixels) ?: return input
        val left = bounds[0]
        val top = bounds[1]
        val newW = bounds[2] - left
        val newH = bounds[3] - top
        return Bitmap.createBitmap(work, left, top, newW, newH)
    }
}
