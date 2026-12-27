/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import android.graphics.BitmapFactory
import androidx.exifinterface.media.ExifInterface
import com.dot.gallery.core.ocr.domain.NormalizedQuad
import com.dot.gallery.core.ocr.domain.OcrDocument
import com.dot.gallery.core.ocr.domain.OcrLimits
import com.dot.gallery.core.ocr.domain.OcrLine
import com.dot.gallery.core.ocr.domain.OcrWord
import com.dot.gallery.core.ocr.domain.stableOcrId
import com.dot.gallery.core.ocr.geometry.OcrCropGeometry

/** The recognizer that [Kind.Texts] comes from. */
internal const val SHARED_RECOGNIZER = "ppocrv6-small-rec"

/** Width and height of a photo, as it's shown. */
internal fun photoSize(path: String): Pair<Int, Int>? = runCatching {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, options)
    val isTurned = ExifInterface(path).rotationDegrees % 180 != 0
    val (width, height) = options.outWidth to options.outHeight
    (if (isTurned) height to width else width to height).takeIf { width > 0 && height > 0 }
}.getOrNull()

/** The index only knows where lines are. Words are placed by how long they are. */
internal fun toDocument(lines: List<SharedLine>, width: Int, height: Int, packId: String): OcrDocument {
    val fullText = StringBuilder()
    val result = mutableListOf<OcrLine>()
    var words = 0
    for (line in lines.take(OcrLimits.MAX_LINES)) {
        if (line.text.isBlank()) continue
        if (fullText.length + line.text.length + 1 > OcrLimits.MAX_TEXT_CODE_POINTS) break
        if (fullText.isNotEmpty()) fullText.append('\n')
        val start = fullText.length
        fullText.append(line.text)
        val box = line.box
        val quad = NormalizedQuad.axisAligned(
            box.left.coerceIn(0f, 1f), box.top.coerceIn(0f, 1f),
            box.right.coerceIn(0f, 1f), box.bottom.coerceIn(0f, 1f)
        )
        val isVertical = (box.bottom - box.top) * height >= (box.right - box.left) * width * OcrCropGeometry.ROTATE_RATIO
        val id = stableOcrId(packId, result.size, line.text, quad.points)
        val score = line.score.coerceIn(0f, 1f)
        result += OcrLine(
            id = id,
            readingIndex = result.size,
            text = line.text,
            startOffset = start,
            endOffset = fullText.length,
            quad = quad,
            confidence = score,
            words = WORD.findAll(line.text).take(OcrLimits.MAX_TOKENS - words).map { word ->
                val (first, end) = word.range.first to word.range.last + 1
                OcrWord(
                    id = stableOcrId(id, words, word.value),
                    readingIndex = words++,
                    text = word.value,
                    startOffset = start + first,
                    endOffset = start + end,
                    quad = OcrCropGeometry.span(
                        quad, first.toFloat() / line.text.length, end.toFloat() / line.text.length, isVertical
                    ),
                    confidence = score,
                )
            }.toList(),
            packId = packId,
        )
    }
    return OcrDocument(
        sourceWidth = width,
        sourceHeight = height,
        fullText = fullText.toString(),
        attemptedPackIds = listOf(packId),
        lines = result,
    )
}

internal fun OcrDocument.toShared(): List<SharedLine> = lines.sortedBy { it.readingIndex }.map { line ->
    val points = line.quad.points
    val box = SharedBox(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
    SharedLine(line.text, box, line.confidence)
}

private val WORD = Regex("""\S+""")
