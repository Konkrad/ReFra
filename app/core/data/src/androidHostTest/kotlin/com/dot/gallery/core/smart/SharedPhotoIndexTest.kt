/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.dot.gallery.core.smart.SharedPhotoIndex.Photo
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.sqrt

/**
 * The index and photos in the resources were made by Photo Archive, and the pictures
 * in there come from ExifTool.
 */
class SharedPhotoIndexTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val driver = BundledSQLiteDriver()
    private val root by lazy { temporary.newFolder("photos ä") }
    private val cache by lazy { temporary.newFolder("cache") }
    private val index get() = File(root, PhotoIndex.NAME)
    private val shared get() = SharedPhotoIndex(cache, driver)

    @Before
    fun copyIndex() = resource(PhotoIndex.NAME).copyTo(index).let { }

    private fun resource(name: String) = File(javaClass.getResource("/photo-index/$name")!!.toURI())

    private fun photo(from: String, to: String, modified: Long = 1_700_000_000): File =
        resource(from).copyTo(File(root, to)).also { it.setLastModified(modified * 1000) }

    private suspend fun import(vararg files: File): Map<Long, FloatArray> {
        val found = mutableMapOf<Long, FloatArray>()
        val ids = shared.import(files.mapIndexed { id, file -> Photo(id.toLong(), file.path) }, Kind.Vector) { id, vector ->
            found[id] = vector
        }
        assertEquals(found.keys, ids)
        return found
    }

    private fun open() = PhotoIndex(root, cache, driver).open()!!

    private fun vector(first: Float) = FloatArray(LENGTH).also {
        it[0] = first
        it[1] = -sqrt(1 - first * first)
    }

    @Test
    fun picturesAreThoseOfExifTool() {
        val pictures = open().use { reader -> reader.files.mapValues { it.value.picture } }
        assertEquals(setOf("2025/11/äpfel.jpg", "progressive.jpg", "sea.png"), pictures.keys)
        assertEquals(pictures["2025/11/äpfel.jpg"], jpegPicture(resource("a.jpg").readBytes()))
        // Also has restart markers.
        assertEquals(pictures["progressive.jpg"], jpegPicture(resource("progressive.jpg").readBytes()))
        assertNull(jpegPicture(resource("sea.png").readBytes()))
        assertNull(jpegPicture(ByteArray(0)))
        // Must not fail with whatever is in there.
        val broken = resource("a.jpg").readBytes()
        for (size in broken.indices step 7) jpegPicture(broken.copyOf(size))
    }

    @Test
    fun findsVectors() = runTest {
        val found = import(
            // Decomposed, like some computers write it.
            photo("a.jpg", "2025/11/a\u0308pfel.jpg"),
            photo("progressive.jpg", "moved/other name.JPG", modified = 5),
            // Moved, but there is no way to tell that it's the same.
            photo("sea.png", "moved/sea.png"),
            photo("sea.png", "sea.png", modified = 5),
            File(root, "gone.jpg"),
        )
        assertEquals(setOf(0L, 1L, 3L), found.keys)
        found.values.forEach { vector ->
            assertEquals(1f, vector.fold(0f) { sum, e -> sum + e * e }, 0.002f)
        }
        assertEquals(emptyList<File>(), cache.listFiles { e -> e.name.startsWith("index-") }!!.toList())
    }

    @Test
    fun addsVectors() = runTest {
        val old = photo("a.jpg", "2025/11/äpfel.jpg")
        // The picture is different, so it's a new one.
        val new = photo("progressive.jpg", "new.jpg").also { file ->
            val data = file.readBytes()
            data[data.size - 5] = (data[data.size - 5] + 1).toByte()
            file.writeBytes(data)
        }
        driver.open(index.path).use {
            it.execSQL("CREATE TABLE later (name TEXT)")
            it.execSQL("INSERT INTO later VALUES ('Ada')")
        }
        val photos = listOf(Photo(1, old.path), Photo(2, new.path), Photo(3, resource("sea.png").path))
        val asked = mutableListOf<Long>()
        val vectors: suspend (List<Long>) -> Map<Long, FloatArray> = { ids ->
            asked += ids
            ids.associateWith { vector(0.3f) }
        }
        shared.export(photos, Kind.Vector, vectors)
        assertEquals(listOf(2L), asked)
        assertArrayEquals(vector(0.3f), import(new).getValue(0), 0.001f)
        open().use {
            assertEquals(4, it.pictures(Kind.Vector)!!.size)
            // Those are up to Photo Archive.
            assertEquals(3, it.files.size)
        }
        driver.open(index.path).use { database ->
            database.prepare("SELECT name FROM later").use {
                it.step()
                assertEquals("Ada", it.getText(0))
            }
        }
        // It's all there now, so it isn't written again.
        val before = index.lastModified()
        shared.export(photos, Kind.Vector, vectors)
        assertEquals(listOf(2L), asked)
        assertEquals(before, index.lastModified())
        assertEquals(setOf("2025", "new.jpg", PhotoIndex.NAME), root.list()!!.toSet())
    }

    private val square = SharedBox(0.25f, 0.25f, 0.5f, 0.5f)

    private suspend fun <T : Any> import(kind: Kind<T>, vararg files: File): Map<Long, T> = buildMap {
        shared.import(files.mapIndexed { id, file -> Photo(id.toLong(), file.path) }, kind) { id, e -> put(id, e) }
    }

    private fun assertBox(left: Float, top: Float, right: Float, bottom: Float, box: SharedBox) =
        assertArrayEquals(
            floatArrayOf(left, top, right, bottom), floatArrayOf(box.left, box.top, box.right, box.bottom), 0.001f
        )

    @Test
    fun findsFacesNamesAndTexts() = runTest {
        // Ada is in the first one, also in its tags. The second has a sign.
        val first = photo("a.jpg", "moved.jpg")
        val second = photo("progressive.jpg", "progressive.jpg")
        val faces = import(Kind.Faces, first, second)
        assertEquals(listOf(2, 0), faces.values.map { it.size })
        assertBox(0.1f, 0.2f, 0.4f, 0.6f, faces.getValue(0)[0].box)
        assertEquals(1f, faces.getValue(0)[0].vector.fold(0f) { sum, e -> sum + e * e }, 0.002f)
        val names = shared.names(listOf(Photo(0, first.path), Photo(1, second.path)))
        assertEquals(setOf(0L), names.keys)
        assertEquals(listOf("Ada"), names.getValue(0).filter { it.isSure }.map { it.name })
        assertBox(0.1f, 0.2f, 0.4f, 0.6f, names.getValue(0)[0].box)
        val texts = import(Kind.Texts, first, second)
        assertEquals(listOf(emptyList(), listOf("Bitte nicht", "füttern!")), texts.values.map { e -> e.map { it.text } })
        assertBox(0.25f, 0.25f, 0.75f, 0.375f, texts.getValue(1)[1].box)
    }

    @Test
    fun addsFacesNamesAndTexts() = runTest {
        val known = photo("a.jpg", "2025/11/äpfel.jpg")
        val new = photo("sea.png", "sea.png").also { it.appendBytes(byteArrayOf(1)) }
        val none = photo("progressive.jpg", "none.jpg").also { it.appendBytes(byteArrayOf(1)) }
        driver.open(index.path).use { it.execSQL("DELETE FROM faces WHERE picture IN (SELECT picture FROM files WHERE path = 'progressive.jpg')") }
        // Of these only the JPEG can be recognized without a row.
        val photos = listOf(Photo(0, known.path), Photo(1, new.path), Photo(2, none.path))
        shared.export(photos, Kind.Faces) { ids -> ids.associateWith { emptyList() } }
        assertEquals(setOf(0L, 2L), import(Kind.Faces, known, new, none).keys)
        assertEquals(0, import(Kind.Faces, none).getValue(0).size)

        val faces = import(Kind.Faces, known).getValue(0)
        val given = mapOf(0L to faces.map { SharedName(it.box, "Bob", isSure = false) } + SharedName(SharedBox(0f, 0.9f, 0.1f, 1f), "Eve", false))
        shared.exportNames(photos, given)
        // Ada is in the photo itself, and nobody is where Eve should be.
        val names = shared.names(photos).getValue(0).map { it.name to it.isSure }
        assertEquals(listOf("Ada" to true, "Bob" to false), names)
        val before = index.lastModified()
        shared.exportNames(photos, given)
        assertEquals(before, index.lastModified())
        val rows = driver.open(index.path).use { database ->
            database.prepare("SELECT count(*), count(vector), (SELECT count(*) FROM people) FROM faces").use {
                it.step()
                List(3) { i -> it.getLong(i) }
            }
        }
        // One of them says that there is no face in sea.png.
        assertEquals(listOf(4L, 2L, 1L), rows)
    }

    @Test
    fun worksWithoutNewTables() = runTest {
        val photo = photo("a.jpg", "a.jpg")
        driver.open(index.path).use { database ->
            listOf("people", "faces", "texts").forEach { database.execSQL("DROP TABLE $it") }
        }
        val photos = listOf(Photo(0, photo.path))
        assertEquals(emptyMap<Long, Any>(), import(Kind.Faces, photo))
        assertEquals(emptyMap<Long, Any>(), shared.names(photos))
        shared.export(photos, Kind.Texts) { ids -> ids.associateWith { listOf(SharedLine("a", square, 1f)) } }
        shared.exportNames(photos, mapOf(0L to listOf(SharedName(square, "Bob", false))))
        assertEquals(setOf(0L), import(photo).keys)
    }

    @Test
    fun leavesOthersAlone() = runTest {
        val photo = photo("a.jpg", "new.jpg")
        for (change in listOf("PRAGMA user_version = 2", "PRAGMA application_id = 5")) {
            driver.open(index.path).use { it.execSQL(change) }
            val before = index.readBytes()
            assertEquals(emptySet<Long>(), import(photo).keys)
            shared.export(listOf(Photo(1, photo.path)), Kind.Vector) { ids -> ids.associateWith { vector(0.3f) } }
            assertArrayEquals(before, index.readBytes())
        }
        index.writeText("damaged")
        assertEquals(emptySet<Long>(), import(photo).keys)
        assertEquals("damaged", index.readText())
        // No index is made where there is none.
        index.delete()
        shared.export(listOf(Photo(1, photo.path)), Kind.Vector) { ids -> ids.associateWith { vector(0.3f) } }
        assertEquals(setOf("new.jpg"), root.list()!!.toSet())
    }

    @Test
    fun storesHalfFloats() {
        val vector = FloatArray(LENGTH) { (if (it % 2 == 0) 1 else -1) / (it + 1f) }
        val length = sqrt(vector.fold(0f) { sum, e -> sum + e * e })
        val stored = decodeVector(encodeVector(vector), LENGTH)
        assertNotNull(stored)
        vector.forEachIndexed { i, e -> assertEquals(e / length, stored!![i], 0.0005f) }
        assertEquals(0x3c, encodeVector(FloatArray(LENGTH).also { it[0] = 2f })[1].toInt())
        assertNull(decodeVector(ByteArray(10), LENGTH))
    }

    private companion object {
        const val LENGTH = 768
    }
}
