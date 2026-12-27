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
 * Exchanges search vectors with other devices, through the [PhotoIndex] of each folder.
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

    /** Passes on the vectors that are known for [photos]. Returns the ids of those. */
    suspend fun import(photos: List<Photo>, onVector: suspend (Long, FloatArray) -> Unit): Set<Long> {
        val found = mutableSetOf<Long>()
        forEachFolder(photos) { index, files ->
            index.open()?.use { reader ->
                if (reader.pictures.isEmpty()) return@use
                files.forEach { (id, file) ->
                    currentCoroutineContext().ensureActive()
                    val picture = pictureOf(file, index.folder, reader) ?: return@forEach
                    if (picture !in reader.pictures) return@forEach
                    onVector(id, reader.vector(picture) ?: return@forEach)
                    found += id
                }
            }
        }
        if (found.isNotEmpty()) printInfo("ml.search", "got ${found.size} vector(s) from shared indexes")
        return found
    }

    /** Adds what the indexes don't have yet, [vectors] returns it for some ids. */
    suspend fun export(photos: List<Photo>, vectors: suspend (List<Long>) -> Map<Long, FloatArray>) {
        forEachFolder(photos) { index, files ->
            val missing = mutableMapOf<String, Long>()
            index.open()?.use { reader ->
                files.forEach { (id, file) ->
                    currentCoroutineContext().ensureActive()
                    val picture = pictureOf(file, index.folder, reader) ?: return@forEach
                    if (picture !in reader.pictures) missing[picture] = id
                }
            }
            var added = 0
            if (missing.isNotEmpty()) {
                val byId = missing.values.chunked(BATCH_SIZE).fold(mutableMapOf<Long, FloatArray>()) { all, ids ->
                    all.apply { putAll(vectors(ids)) }
                }
                added = index.add(missing.mapNotNull { (picture, id) -> byId[id]?.let { picture to it } }.toMap())
            }
            if (added > 0) printInfo("ml.search", "added $added vector(s) to ${index.folder}")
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

    private companion object {
        const val BATCH_SIZE = 500
        const val MAX_SIZE = 100L * 1024 * 1024
        val JPEG = setOf("jpg", "jpeg")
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
