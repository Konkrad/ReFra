/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import android.content.Context
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dot.gallery.core.logging.printInfo
import com.dot.gallery.core.logging.printWarn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/**
 * Exchanges what was found in photos with other devices, through the [PhotoIndex] of each folder.
 * Only folders that have one already take part. So photos that a computer has looked
 * at don't have to be looked at again here, and the other way round.
 */
class SharedPhotoIndex internal constructor(
    private val temporary: File,
    private val driver: SQLiteDriver,
) {
    @Inject
    constructor(context: Context) : this(File(context.cacheDir, "photo-index"), BundledSQLiteDriver())

    class Photo(val id: Long, val path: String)

    /** Passes on what is known for [photos]. Returns the ids of those. */
    suspend fun <T : Any> import(photos: List<Photo>, kind: Kind<T>, onFound: suspend (Long, T) -> Unit): Set<Long> {
        val found = mutableSetOf<Long>()
        forEachFolder(photos) { index, files ->
            index.open()?.use { reader ->
                val pictures = reader.pictures(kind)
                if (pictures.isNullOrEmpty()) return@use
                files.forEach { (id, file) ->
                    currentCoroutineContext().ensureActive()
                    val picture = pictureOf(file, index.folder, reader) ?: return@forEach
                    if (picture !in pictures) return@forEach
                    onFound(id, reader.get(kind, picture) ?: return@forEach)
                    found += id
                }
            }
        }
        if (found.isNotEmpty()) printInfo("ml.search", "got $kind of ${found.size} photo(s) from shared indexes")
        return found
    }

    /** Who is in [photos], as far as that is known. */
    suspend fun names(photos: List<Photo>): Map<Long, List<SharedName>> {
        val found = mutableMapOf<Long, List<SharedName>>()
        forEachFolder(photos) { index, files ->
            index.open()?.use { reader ->
                if (reader.names.isEmpty()) return@use
                files.forEach { (id, file) ->
                    currentCoroutineContext().ensureActive()
                    val picture = pictureOf(file, index.folder, reader) ?: return@forEach
                    reader.names[picture]?.let { found[id] = it }
                }
            }
        }
        return found
    }

    /** Passes on [names] that were given here, but leaves those alone that are in the photo itself. */
    suspend fun exportNames(photos: List<Photo>, names: Map<Long, List<SharedName>>) {
        forEachFolder(photos.filter { it.id in names }) { index, files ->
            val changes = mutableMapOf<Pair<String, Int>, String>()
            index.open()?.use { reader ->
                files.forEach { (id, file) ->
                    currentCoroutineContext().ensureActive()
                    val picture = pictureOf(file, index.folder, reader) ?: return@forEach
                    val faces = reader.get(Kind.Faces, picture)?.map { it.box } ?: return@forEach
                    val known = reader.names[picture].orEmpty()
                    names.getValue(id).forEach { given ->
                        val number = given.box.closest(faces) ?: return@forEach
                        val isKnown = known.any {
                            if (it.isSure) it.box.overlap(faces[number]) >= SAME_NAMED_FACE
                            else it.name == given.name && it.box.overlap(faces[number]) > ALMOST_ALL
                        }
                        if (!isKnown) changes[picture to number] = given.name
                    }
                }
            }
            index.name(changes)
        }
    }

    /** Adds what the indexes don't have yet, [values] returns it for some ids. */
    suspend fun <T : Any> export(photos: List<Photo>, kind: Kind<T>, values: suspend (List<Long>) -> Map<Long, T>) {
        forEachFolder(photos) { index, files ->
            val missing = mutableMapOf<String, Long>()
            index.open()?.use { reader ->
                val pictures = reader.pictures(kind) ?: return@use
                files.forEach { (id, file) ->
                    currentCoroutineContext().ensureActive()
                    val picture = pictureOf(file, index.folder, reader) ?: return@forEach
                    if (picture !in pictures) missing[picture] = id
                }
            }
            var added = 0
            if (missing.isNotEmpty()) {
                val byId = missing.values.chunked(BATCH_SIZE).fold(mutableMapOf<Long, T>()) { all, ids ->
                    all.apply { putAll(values(ids)) }
                }
                added = index.add(kind, missing.mapNotNull { (picture, id) -> byId[id]?.let { picture to it } }.toMap())
            }
            if (added > 0) printInfo("ml.search", "added $kind of $added photo(s) to ${index.folder}")
        }
    }

    /** One that can't be used must not keep the others, or the scan, from working. */
    private suspend fun forEachFolder(
        photos: List<Photo>,
        action: suspend (PhotoIndex, List<Pair<Long, File>>) -> Unit
    ) = withContext(Dispatchers.IO) {
        val folders = mutableMapOf<File, File?>()
        photos.map { it.id to File(it.path) }
            .groupBy { (_, file) ->
                file.parentFile?.let { parent -> folders.getOrPut(parent) { PhotoIndex.folderOf(file) } }
            }
            .forEach { (folder, files) ->
                if (folder == null) return@forEach
                try {
                    action(PhotoIndex(folder, temporary, driver), files)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    printWarn("ml.search", "can't use the index of $folder", ctx = mapOf("error" to e.toString()))
                }
            }
    }

    private val pictures by lazy { PictureCache(File(temporary, "pictures.txt")) }

    private fun pictureOf(file: File, folder: File, reader: PhotoIndex.Reader): String? {
        val size = file.length()
        val modified = file.lastModified() / 1000
        if (size == 0L) return null
        val row = reader.files[PhotoIndex.pathIn(folder, file)]?.takeIf { it.size == size }
        if (row?.modified == modified) return row.picture
        // Not all sync tools keep the time. For other types there is no better way to tell.
        if (file.extension.lowercase() !in JPEG) return row?.picture
        if (size > MAX_SIZE) return null
        return pictures.get("$size $modified ${file.path}") { runCatching { jpegPicture(file.readBytes()) }.getOrNull() }
    }

    companion object {
        /** How much a box around a name and one around a face have to overlap. Apps draw them differently. */
        const val SAME_NAMED_FACE = 0.3f

        /** Which of [boxes] is the same face as this one, both found by a model. */
        private fun SharedBox.closest(boxes: List<SharedBox>): Int? =
            boxes.indices.maxByOrNull { overlap(boxes[it]) }?.takeIf { overlap(boxes[it]) >= SAME_FACE }

        private const val SAME_FACE = 0.5f
        private const val ALMOST_ALL = 0.99f
        private const val BATCH_SIZE = 500
        private const val MAX_SIZE = 100L * 1024 * 1024
        private val JPEG = setOf("jpg", "jpeg")
    }
}

/** So that photos the index has no row for don't have to be read on every scan. */
private class PictureCache(private val file: File) {
    private val pictures: MutableMap<String, String> = mutableMapOf<String, String>().apply {
        if (file.isFile) file.forEachLine { line ->
            val (picture, key) = line.split(" ", limit = 2).takeIf { it.size == 2 } ?: return@forEachLine
            put(key, picture)
        }
    }

    @Synchronized
    fun get(key: String, create: () -> String?): String? {
        pictures[key]?.let { return it.takeIf { it != NONE } }
        val picture = create()
        if ('\n' !in key && '\r' !in key) {
            pictures[key] = picture ?: NONE
            file.parentFile?.mkdirs()
            file.appendText("${picture ?: NONE} $key\n")
        }
        return picture
    }

    private companion object {
        const val NONE = "none"
    }
}
