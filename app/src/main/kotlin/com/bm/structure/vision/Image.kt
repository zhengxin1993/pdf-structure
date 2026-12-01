package com.bm.structure.vision

import java.awt.image.BufferedImage

/**
 * 页面图像：ARGB 打包的 int 数组，原点左上。
 *
 * 用裸数组而不是 BufferedImage 是为了让缩放/裁剪保持纯算术，模型预处理时直接按通道取值，
 * 不必在经过 Graphics2D 的绘制管线（那一层会引入色彩转换和额外内存）。
 */
class Img(val w: Int, val h: Int, val px: IntArray) {

    /** 按像素范围裁剪，越界自动夹到图内。 */
    fun crop(box: Box): Img {
        val x1 = box.x1.toInt().coerceIn(0, w - 1)
        val y1 = box.y1.toInt().coerceIn(0, h - 1)
        val x2 = Math.ceil(box.x2.toDouble()).toInt().coerceIn(x1 + 1, w)
        val y2 = Math.ceil(box.y2.toDouble()).toInt().coerceIn(y1 + 1, h)
        val cw = x2 - x1
        val ch = y2 - y1
        val out = IntArray(cw * ch)
        for (y in 0 until ch) System.arraycopy(px, (y1 + y) * w + x1, out, y * cw, cw)
        return Img(cw, ch, out)
    }

    /** 双线性缩放（与 PIL 的 BILINEAR 同量级，模型对这点差异不敏感）。 */
    fun resize(nw: Int, nh: Int): Img {
        if (nw == w && nh == h) return this
        val out = IntArray(nw * nh)
        val sx = w.toDouble() / nw
        val sy = h.toDouble() / nh
        for (y in 0 until nh) {
            val fy = minOf(h - 1.0, (y + 0.5) * sy - 0.5)
            val y0 = maxOf(0, Math.floor(fy).toInt())
            val y1 = minOf(h - 1, y0 + 1)
            val wy = fy - y0
            for (x in 0 until nw) {
                val fx = minOf(w - 1.0, (x + 0.5) * sx - 0.5)
                val x0 = maxOf(0, Math.floor(fx).toInt())
                val x1 = minOf(w - 1, x0 + 1)
                val wx = fx - x0
                val p00 = px[y0 * w + x0]
                val p01 = px[y0 * w + x1]
                val p10 = px[y1 * w + x0]
                val p11 = px[y1 * w + x1]
                val r = lerp(p00 shr 16 and 255, p01 shr 16 and 255, p10 shr 16 and 255, p11 shr 16 and 255, wx, wy)
                val g = lerp(p00 shr 8 and 255, p01 shr 8 and 255, p10 shr 8 and 255, p11 shr 8 and 255, wx, wy)
                val b = lerp(p00 and 255, p01 and 255, p10 and 255, p11 and 255, wx, wy)
                out[y * nw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Img(nw, nh, out)
    }

    fun toBufferedImage(): BufferedImage {
        val bi = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        bi.setRGB(0, 0, w, h, px, 0, w)
        return bi
    }

    companion object {
        fun of(bi: BufferedImage): Img {
            val w = bi.width
            val h = bi.height
            return Img(w, h, bi.getRGB(0, 0, w, h, null, 0, w))
        }

        private fun lerp(a: Int, b: Int, c: Int, d: Int, wx: Double, wy: Double): Int {
            val top = a + (b - a) * wx
            val bot = c + (d - c) * wx
            return Math.round(top + (bot - top) * wy).toInt()
        }
    }
}

/** 像素坐标框：x1/y1 左上，x2/y2 右下（右、下为开区间）。 */
data class Box(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    val w: Float get() = x2 - x1
    val h: Float get() = y2 - y1
    val cx: Float get() = (x1 + x2) / 2f
    val cy: Float get() = (y1 + y2) / 2f

    fun expand(d: Float) = Box(x1 - d, y1 - d, x2 + d, y2 + d)

    fun contains(x: Float, y: Float) = x >= x1 && x <= x2 && y >= y1 && y <= y2

    fun area(): Float = (w.coerceAtLeast(0f)) * (h.coerceAtLeast(0f))

    fun iou(o: Box): Float {
        val ix = minOf(x2, o.x2) - maxOf(x1, o.x1)
        val iy = minOf(y2, o.y2) - maxOf(y1, o.y1)
        if (ix <= 0f || iy <= 0f) return 0f
        val inter = ix * iy
        return inter / (area() + o.area() - inter).coerceAtLeast(1e-6f)
    }

    /** 平移到新的原点（用于把表格局部坐标换算回页面坐标）。 */
    fun shift(dx: Float, dy: Float) = Box(x1 + dx, y1 + dy, x2 + dx, y2 + dy)
}
