/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import com.dot.gallery.cloud.core.ProviderType
import com.dot.gallery.data.entity.DetectedFaceEntity
import com.dot.gallery.data.entity.FaceExclusionEntity
import com.dot.gallery.data.entity.FaceLinkEntity
import com.dot.gallery.data.entity.FaceLinkKind
import com.dot.gallery.data.entity.FaceSuppressionEntity
import com.dot.gallery.data.entity.PersonEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class SharedNamesTest {
    private fun face(id: Long, left: Float, person: String? = null) = DetectedFaceEntity(
        id = id, mediaId = 7, personId = person, embedding = ByteArray(4),
        left = left, top = 0.1f, right = left + 0.2f, bottom = 0.3f
    )

    private fun name(name: String, left: Float, isSure: Boolean = true) =
        SharedName(SharedBox(left, 0.1f, left + 0.2f, 0.3f), name, isSure)

    private fun person(id: String, name: String) = PersonEntity(id, name, ProviderType.LOCAL_PEOPLE)

    private fun find(
        names: List<SharedName>,
        faces: List<DetectedFaceEntity>,
        links: List<FaceLinkEntity> = emptyList(),
        exclusions: List<FaceExclusionEntity> = emptyList(),
        suppressions: List<FaceSuppressionEntity> = emptyList(),
    ) = newNames(
        mapOf(7L to names, 8L to names), faces, listOf(person("a", "Ada"), person("b", "")),
        links, exclusions, suppressions
    ).map { Triple(it.face.id, it.name, it.isSure) }

    @Test
    fun namesFaces() {
        val faces = listOf(face(1, 0.1f), face(2, 0.6f, person = "b"))
        val names = listOf(name("Guess", 0.12f, isSure = false), name("Ada", 0.15f), name("Bob", 0.6f, isSure = false))
        assertEquals(listOf(Triple(1L, "Ada", true), Triple(2L, "Bob", false)), find(names, faces))
        // Nobody is there.
        assertEquals(emptyList<Any>(), find(listOf(name("Eve", 0.35f)), faces))
        // Only says that there is no face.
        assertEquals(emptyList<Any>(), find(names, listOf(face(3, 0f).copy(embedding = null))))
    }

    @Test
    fun keepsWhatWasDecidedHere() {
        val names = listOf(name("ada", 0.1f))
        assertEquals(1, find(names, listOf(face(1, 0.1f, person = "b"))).size)
        assertEquals(0, find(listOf(name("Bob", 0.1f)), listOf(face(1, 0.1f, person = "a"))).size)
        val faces = listOf(face(1, 0.1f))
        for (kind in FaceLinkKind.entries) {
            val link = FaceLinkEntity(0, 7, 0.1f, 0.1f, 0.3f, 0.3f, "a", kind)
            assertEquals(0, find(names, faces, links = listOf(link)).size)
            assertEquals(1, find(names, faces, links = listOf(link.copy(mediaId = 8))).size)
        }
        assertEquals(0, find(names, faces, exclusions = listOf(FaceExclusionEntity(7, "a"))).size)
        assertEquals(0, find(names, faces, suppressions = listOf(FaceSuppressionEntity(7, 0.1f, 0.1f, 0.3f, 0.3f))).size)
    }
}
