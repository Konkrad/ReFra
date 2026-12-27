/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import org.junit.Assert.assertEquals
import org.junit.Test

class SharedTextTest {
    @Test
    fun keepsText() {
        val lines = listOf(
            SharedLine("Bitte nicht", SharedBox(0.1f, 0.1f, 0.65f, 0.2f), 0.9f),
            // Rounding can make it a bit too big.
            SharedLine("füttern!", SharedBox(0.8f, 0.3f, 1.0001f, 1f), 0.8f),
        )
        val document = toDocument(lines, width = 400, height = 300, packId = "latin")
        assertEquals("Bitte nicht\nfüttern!", document.fullText)
        assertEquals(listOf("Bitte", "nicht", "füttern!"), document.lines.flatMap { it.words }.map { it.text })
        val nicht = document.lines[0].words[1]
        assertEquals("nicht", document.fullText.substring(nicht.startOffset, nicht.endOffset))
        assertEquals(0.4f, nicht.quad.topLeft.x, 0.001f)
        // This one goes from top to bottom.
        assertEquals(1f, document.lines[1].words[0].quad.topRight.x, 0.001f)

        val shared = document.toShared()
        assertEquals(lines.map { it.text }, shared.map { it.text })
        assertEquals(0.65f, shared[0].box.right, 0.001f)
        assertEquals(1f, shared[1].box.right, 0f)
        assertEquals(emptyList<SharedLine>(), toDocument(emptyList(), 4, 3, "latin").toShared())
    }
}
