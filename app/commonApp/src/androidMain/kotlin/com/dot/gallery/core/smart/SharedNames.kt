/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import com.dot.gallery.data.entity.DetectedFaceEntity
import com.dot.gallery.data.entity.FaceExclusionEntity
import com.dot.gallery.data.entity.FaceLinkEntity
import com.dot.gallery.data.entity.FaceSuppressionEntity
import com.dot.gallery.data.entity.PersonEntity

internal data class NewName(val face: DetectedFaceEntity, val name: String, val isSure: Boolean)

internal val DetectedFaceEntity.box get() = SharedBox(left, top, right, bottom)

internal fun nameKey(name: String) = name.trim().lowercase()

/**
 * Which faces get a name from another device. What was decided on this phone counts more,
 * so those with a named person, or with anything that was said about them, stay as they are.
 */
internal fun newNames(
    names: Map<Long, List<SharedName>>,
    faces: List<DetectedFaceEntity>,
    persons: List<PersonEntity>,
    links: List<FaceLinkEntity>,
    exclusions: List<FaceExclusionEntity>,
    suppressions: List<FaceSuppressionEntity>,
): List<NewName> {
    val decidedPersons = persons.filter { it.name.isNotBlank() || it.hidden }.mapTo(mutableSetOf()) { it.id }
    val keys = persons.associate { it.id to nameKey(it.name) }
    val decided = links.map { it.mediaId to SharedBox(it.left, it.top, it.right, it.bottom) } +
        suppressions.map { it.mediaId to SharedBox(it.left, it.top, it.right, it.bottom) }
    val decidedByPhoto = decided.groupBy({ it.first }, { it.second })
    val excluded = exclusions.mapTo(mutableSetOf()) { it.mediaId to keys[it.personId] }
    return faces.filter { it.embedding != null && it.mediaId in names }.groupBy { it.mediaId }
        .flatMap { (photo, inPhoto) ->
            val taken = mutableSetOf<Long>()
            // Those that are sure come first.
            names.getValue(photo).sortedByDescending { it.isSure }.mapNotNull { name ->
                val face = inPhoto.maxBy { it.box.overlap(name.box) }
                val isRight = name.name.isNotBlank() &&
                    face.box.overlap(name.box) >= SharedPhotoIndex.SAME_NAMED_FACE &&
                    face.personId !in decidedPersons &&
                    decidedByPhoto[photo].orEmpty().none { it.overlap(face.box) >= FaceClusterer.LINK_MATCH_IOU } &&
                    (photo to nameKey(name.name)) !in excluded &&
                    taken.add(face.id)
                if (isRight) NewName(face, name.name.trim(), name.isSure) else null
            }
        }
}
