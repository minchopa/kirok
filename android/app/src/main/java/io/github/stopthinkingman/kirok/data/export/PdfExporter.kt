package io.github.stopthinkingman.kirok.data.export

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A4 PDF with [PdfDocument] + [StaticLayout] (§6.10): system font (Hangul via the platform fallback), headings, bullets,
 * check boxes, speaker lines and optional photos. Page breaks come from [PdfLayout.paginate]; at most 200 pages.
 */
object PdfExporter {
    private const val IMAGE_MAX_H = 320f

    class Result(val bytes: ByteArray, val pages: Int, val truncated: Boolean)

    fun render(input: ExportInput, options: ExportOptions, photoFile: (String) -> File? = { null }): Result {
        val blocks = PdfLayout.blocks(input, options)
        val width = PdfLayout.contentWidth.toInt()
        fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            textSize = size; this.color = color; typeface = Typeface.create(Typeface.DEFAULT, if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
        val layouts = blocks.map { b ->
            when (b.kind) {
                PdfBlock.Kind.IMAGE -> null
                else -> {
                    val (p, prefix, indent) = when (b.kind) {
                        PdfBlock.Kind.TITLE -> Triple(paint(20f, true), "", 0)
                        PdfBlock.Kind.META -> Triple(paint(10f, color = Color.DKGRAY), "", 0)
                        PdfBlock.Kind.HEADING -> Triple(paint(14f, true), "", 0)
                        PdfBlock.Kind.BULLET -> Triple(paint(11f), "• ", 10)
                        PdfBlock.Kind.TODO -> Triple(paint(11f), "□ ", 10)
                        PdfBlock.Kind.SPEAKER -> Triple(paint(9.5f, true, Color.rgb(60, 80, 140)), "", 0)
                        else -> Triple(paint(11f), "", 0)
                    }
                    val text = prefix + b.text
                    StaticLayout.Builder.obtain(text, 0, text.length, p, width - indent)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(2f, 1f).setIncludePad(false).build() to indent
                }
            }
        }
        val images = blocks.map { b -> if (b.kind == PdfBlock.Kind.IMAGE) b.photoPath?.let(photoFile)?.takeIf { it.isFile } else null }
        val heights = blocks.indices.map { i ->
            val l = layouts[i]
            if (l != null) (0 until l.first.lineCount).map { (l.first.getLineBottom(it) - l.first.getLineTop(it)).toFloat() }
            else images[i]?.let { f ->
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, o)
                if (o.outWidth <= 0) emptyList() else listOf(minOf(IMAGE_MAX_H, o.outHeight * (PdfLayout.contentWidth / o.outWidth)))
            }.orEmpty()
        }
        val pages = PdfLayout.paginate(heights)
        val doc = PdfDocument()
        try {
            for (p in 0 until pages.pageCount) {
                val page = doc.startPage(PdfDocument.PageInfo.Builder(PdfLayout.PAGE_W.toInt(), PdfLayout.PAGE_H.toInt(), p + 1).create())
                val canvas = page.canvas
                for (pl in pages.placements.filter { it.page == p }) {
                    val l = layouts[pl.block]
                    val top = PdfLayout.MARGIN + pl.y
                    if (l != null) {
                        val (layout, indent) = l
                        val from = layout.getLineTop(pl.lineStart).toFloat()
                        val to = layout.getLineBottom(pl.lineEnd - 1).toFloat()
                        canvas.save()
                        canvas.translate(PdfLayout.MARGIN + indent, top - from)
                        canvas.clipRect(0f, from, layout.width.toFloat(), to)
                        layout.draw(canvas)
                        canvas.restore()
                    } else images[pl.block]?.let { f ->
                        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return@let
                        val h = heights[pl.block].firstOrNull() ?: return@let
                        val w = minOf(PdfLayout.contentWidth, h * bmp.width / bmp.height)
                        canvas.drawBitmap(bmp, Rect(0, 0, bmp.width, bmp.height), RectF(PdfLayout.MARGIN, top, PdfLayout.MARGIN + w, top + h), null)
                        bmp.recycle()
                    }
                }
                val footer = paint(8f, color = Color.GRAY)
                canvas.drawText("${p + 1} / ${pages.pageCount}" + if (pages.truncated && p == pages.pageCount - 1) " · 200쪽에서 잘림" else "",
                    PdfLayout.MARGIN, PdfLayout.PAGE_H - 20f, footer)
                doc.finishPage(page)
            }
            val out = ByteArrayOutputStream()
            doc.writeTo(out)
            return Result(out.toByteArray(), pages.pageCount, pages.truncated)
        } finally {
            doc.close()
        }
    }
}
