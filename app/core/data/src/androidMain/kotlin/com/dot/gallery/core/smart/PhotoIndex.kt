/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The `photo-index.sqlite` that Photo Archive keeps in each folder with photos, and
 * that is synced between devices. The format is described in
 * https://github.com/Konkrad/photo-archive/blob/main/docs/index-format.md
 *
 * This only reads it, and adds vectors, faces and texts. What is in `files` and
 * `people` is left to Photo Archive,
 * as it trusts the keywords in there. The file may be synced at any moment, so this
 * only ever works on copies.
 */
class PhotoIndex(
    val folder: File,
    private val temporary: File,
    private val driver: SQLiteDriver,
) {
    private val file = File(folder, NAME)

    class Row(val size: Long, val modified: Long, val picture: String)

    /** Opens a copy. Returns null if there is no index, or none that can be used. */
    fun open(): Reader? {
        if (!file.isFile) return null
        val copy = copy()
        return try {
            Reader(copy, connect(copy))
        } catch (e: Exception) {
            delete(copy)
            throw e
        }
    }

    /** Adds what is found in pictures, and returns how many were new. */
    fun <T : Any> add(kind: Kind<T>, values: Map<String, T>): Int =
        if (values.isEmpty()) 0 else change { kind.add(it, values) }

    /** Sets the name of faces, by the picture and number of each. */
    fun name(names: Map<Pair<String, Int>, String>): Int = if (names.isEmpty()) 0 else change { connection ->
        connection.prepare(
            "UPDATE faces SET name = ? WHERE picture = ? AND number = ?" +
                " AND model = (SELECT id FROM models WHERE name = ?)"
        ).use {
            names.forEach { (face, name) ->
                it.bindText(1, name)
                it.bindText(2, face.first)
                it.bindLong(3, face.second.toLong())
                it.bindText(4, Kind.Faces.model)
                it.step()
                it.reset()
            }
        }
        names.size
    }

    /** [action] returns how much it changed. */
    private fun change(action: (SQLiteConnection) -> Int): Int {
        repeat(MAX_TRIES) {
            val before = state()
            val copy = copy()
            try {
                val changed = connect(copy).use { connection ->
                    // The copy is thrown away if this fails, and nothing may be next to it.
                    connection.prepare("PRAGMA journal_mode = MEMORY").use { it.step() }
                    connection.execSQL("BEGIN")
                    action(connection).also { connection.execSQL("COMMIT") }
                }
                if (changed == 0) return 0
                if (publish(copy, before)) return changed
            } finally {
                delete(copy)
            }
        }
        error("$file is changed all the time")
    }

    inner class Reader internal constructor(
        private val copy: File,
        private val connection: SQLiteConnection,
    ) : AutoCloseable {
        /** By [pathIn] the folder. */
        val files: Map<String, Row> = buildMap {
            connection.prepare("SELECT path, size, modified, picture FROM files").use {
                while (it.step()) put(it.getText(0), Row(it.getLong(1), it.getLong(2), it.getText(3)))
            }
        }

        private val pictures = mutableMapOf<Kind<*>, Set<String>?>()

        /** Those that were looked at. Null if this index has nothing of that kind at all. */
        fun pictures(kind: Kind<*>): Set<String>? = pictures.getOrPut(kind) { kind.pictures(connection) }

        fun <T : Any> get(kind: Kind<T>, picture: String): T? = kind.get(connection, picture)

        /** By picture. */
        val names: Map<String, List<SharedName>> by lazy {
            val names = mutableMapOf<String, MutableList<SharedName>>()
            fun read(sql: String, isSure: Boolean) = connection.prepare(sql).use {
                while (it.step()) {
                    names.getOrPut(it.getText(0)) { mutableListOf() } += SharedName(it.box(2), it.getText(1), isSure)
                }
            }
            if (connection.has("people")) {
                read("SELECT picture, name, x, y, width, height FROM people JOIN files USING (path) WHERE x IS NOT NULL", true)
            }
            if (connection.has("faces")) {
                read("SELECT picture, name, x, y, width, height FROM faces WHERE name IS NOT NULL AND x IS NOT NULL", false)
            }
            names
        }

        override fun close() {
            connection.close()
            delete(copy)
        }
    }

    private fun connect(copy: File): SQLiteConnection {
        val connection = driver.open(copy.path)
        try {
            val application = connection.number("PRAGMA application_id")
            check(application == APPLICATION) { "$file is from another app" }
            val version = connection.number("PRAGMA user_version")
            check(version == VERSION) { "$file has version $version, this app knows $VERSION" }
            return connection
        } catch (e: Exception) {
            connection.close()
            throw e
        }
    }

    private fun copy(): File {
        temporary.mkdirs()
        return File(temporary, "index-${UUID.randomUUID()}.sqlite").also { file.copyTo(it) }
    }

    /** Returns false if someone else changed it in the meantime. */
    private fun publish(copy: File, before: Any): Boolean {
        val next = File(folder, TEMPORARY + UUID.randomUUID())
        try {
            FileOutputStream(next).use { target ->
                copy.inputStream().use { it.copyTo(target) }
                target.fd.sync()
            }
            if (state() != before) return false
            Files.move(
                next.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
            )
            return true
        } finally {
            next.delete()
        }
    }

    private fun state(): Any = file.length() to file.lastModified()

    private fun delete(copy: File) {
        copy.delete()
        File("${copy.path}-journal").delete()
    }

    companion object {
        const val NAME = "photo-index.sqlite"
        private const val APPLICATION = 0x50686F74L
        private const val VERSION = 1L
        private const val MAX_TRIES = 5
        // Photo Archive ignores and cleans up files that start like this.
        private const val TEMPORARY = ".photo-check-tmp-"

        /** The closest folder around [path] that has an index. */
        fun folderOf(path: File): File? =
            generateSequence(path.parentFile) { it.parentFile }.firstOrNull { File(it, NAME).isFile }

        /** Paths are the same on every device, so "ä" is always one character. */
        fun pathIn(folder: File, path: File): String =
            Normalizer.normalize(path.relativeTo(folder).invariantSeparatorsPath, Normalizer.Form.NFC)
    }
}

/** Goes from 0 to 1, in the photo as it's shown. */
class SharedBox(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    /** Overlap of the two, compared with both of them together. */
    fun overlap(other: SharedBox): Float {
        val width = min(right, other.right) - max(left, other.left)
        val height = min(bottom, other.bottom) - max(top, other.top)
        if (width <= 0 || height <= 0) return 0f
        return width * height / (area + other.area - width * height)
    }

    private val area get() = (right - left) * (bottom - top)
}

class SharedFace(val box: SharedBox, val score: Float, val vector: FloatArray)

/** [isSure] if it's in the photo itself, where someone confirmed it. */
class SharedName(val box: SharedBox, val name: String, val isSure: Boolean)

class SharedLine(val text: String, val box: SharedBox, val score: Float)

/** Something that a [model] finds in a picture. Each has a table of its own. */
sealed class Kind<T : Any>(private val table: String, val model: String, private val length: Int) {
    /** The search vector of the whole picture. */
    data object Vector : Kind<FloatArray>("vectors", "embeddinggemma-2-q4", 768) {
        override val select = "SELECT vector FROM vectors"
        override val insert = "INSERT INTO vectors (picture, model, vector) VALUES (?, ?, ?)"
        override fun read(row: SQLiteStatement) =
            if (row.step()) decodeVector(row.getBlob(0), length = 768) else null

        override fun write(insert: SQLiteStatement, value: FloatArray) {
            insert.bindBlob(3, encodeVector(value))
            insert.step()
        }
    }

    /** All faces in a picture, which can be none. */
    data object Faces : InPicture<SharedFace>("faces", "yunet-640-sface-int8", 128, "vector") {
        override fun read(row: SQLiteStatement, box: SharedBox, score: Float) =
            decodeVector(row.getBlob(0), length = 128)?.let { SharedFace(box, score, it) }

        override fun write(insert: SQLiteStatement, index: Int, value: SharedFace) {
            insert.bindBlob(index, encodeVector(value.vector))
        }

        override fun box(value: SharedFace) = value.box
        override fun score(value: SharedFace) = value.score
    }

    /** All lines of text in a picture, in the order to read them. */
    data object Texts : InPicture<SharedLine>("texts", "ppocrv6-small", 0, "text") {
        override fun read(row: SQLiteStatement, box: SharedBox, score: Float) =
            SharedLine(row.getText(0), box, score)

        override fun write(insert: SQLiteStatement, index: Int, value: SharedLine) =
            insert.bindText(index, value.text)

        override fun box(value: SharedLine) = value.box
        override fun score(value: SharedLine) = value.score
    }

    /** Things that have a place in the picture. If there are none, a single row says so. */
    sealed class InPicture<E : Any>(table: String, model: String, length: Int, value: String) :
        Kind<List<E>>(table, model, length) {
        protected abstract fun read(row: SQLiteStatement, box: SharedBox, score: Float): E?
        protected abstract fun write(insert: SQLiteStatement, index: Int, value: E)
        protected abstract fun box(value: E): SharedBox
        protected abstract fun score(value: E): Float

        override val select = "SELECT $value, x, y, width, height, score FROM $table"
        override val order = " ORDER BY number"
        override val insert =
            "INSERT INTO $table (picture, model, number, $value, x, y, width, height, score)" +
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"

        override fun read(row: SQLiteStatement): List<E>? {
            var isThere = false
            val found = mutableListOf<E>()
            while (row.step()) {
                isThere = true
                if ((0..5).none(row::isNull)) read(row, row.box(1), row.getDouble(5).toFloat())?.let(found::add)
            }
            return found.takeIf { isThere }
        }

        override fun write(insert: SQLiteStatement, value: List<E>) {
            if (value.isEmpty()) {
                insert.bindLong(3, 0)
                (4..9).forEach(insert::bindNull)
                insert.step()
            }
            value.forEachIndexed { number, e ->
                insert.bindLong(3, number.toLong())
                write(insert, 4, e)
                val box = box(e)
                listOf(box.left, box.top, box.right - box.left, box.bottom - box.top, score(e))
                    .forEachIndexed { i, size -> insert.bindDouble(5 + i, size.toDouble()) }
                insert.step()
                insert.reset()
            }
        }
    }

    protected abstract val select: String
    protected open val order = ""
    protected abstract val insert: String
    protected abstract fun read(row: SQLiteStatement): T?

    /** The picture and model are there already. */
    protected abstract fun write(insert: SQLiteStatement, value: T)

    internal fun pictures(connection: SQLiteConnection): Set<String>? {
        if (!connection.has(table)) return null
        return buildSet {
            connection.prepare("SELECT DISTINCT picture FROM $table JOIN models ON models.id = model WHERE models.name = ?").use {
                it.bindText(1, model)
                while (it.step()) add(it.getText(0))
            }
        }
    }

    internal fun get(connection: SQLiteConnection, picture: String): T? = connection.prepare(
        "$select WHERE picture = ? AND model = (SELECT id FROM models WHERE name = ?)$order"
    ).use {
        it.bindText(1, picture)
        it.bindText(2, model)
        read(it)
    }

    internal fun add(connection: SQLiteConnection, values: Map<String, T>): Int {
        connection.prepare("INSERT OR IGNORE INTO models (name, length) VALUES (?, ?)").use {
            it.bindText(1, model)
            it.bindLong(2, length.toLong())
            it.step()
        }
        val id = connection.prepare("SELECT id FROM models WHERE name = ?").use {
            it.bindText(1, model)
            check(it.step())
            it.getLong(0)
        }
        val known = pictures(connection) ?: return 0
        val missing = values.filterKeys { it !in known }
        connection.prepare(insert).use {
            missing.forEach { (picture, value) ->
                it.bindText(1, picture)
                it.bindLong(2, id)
                write(it, value)
                it.reset()
            }
        }
        return missing.size
    }
}

private fun SQLiteStatement.box(first: Int): SharedBox {
    val (x, y, width, height) = List(4) { getDouble(first + it).toFloat() }
    return SharedBox(x, y, x + width, y + height)
}

private fun SQLiteConnection.number(sql: String): Long = prepare(sql).use {
    check(it.step())
    it.getLong(0)
}

/** Older ones don't have all of them. */
private fun SQLiteConnection.has(table: String): Boolean =
    number("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = '$table'") > 0

/** 16 bit floats, little endian. The length is made exactly 1 again. */
internal fun encodeVector(vector: FloatArray): ByteArray {
    val length = sqrt(vector.fold(0.0) { sum, e -> sum + e * e })
    val buffer = ByteBuffer.allocate(vector.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    vector.forEach { value ->
        val number = value / length
        val size = abs(number)
        // None is above 1, so this can't overflow.
        val exponent = max(Math.getExponent(size), -14)
        val bits = ((exponent + 14) shl 10) + Math.rint(Math.scalb(size, 10 - exponent)).toInt()
        buffer.putShort((if (number < 0) bits or 0x8000 else bits).toShort())
    }
    return buffer.array()
}

/** Returns null if it isn't a vector of ours. */
internal fun decodeVector(data: ByteArray, length: Int): FloatArray? {
    if (data.size != length * 2) return null
    val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    return FloatArray(length) {
        val bits = buffer.getShort().toInt() and 0xffff
        val exponent = (bits shr 10) and 0x1f
        val fraction = bits and 0x3ff
        if (exponent == 0x1f) return null
        val size = if (exponent == 0) Math.scalb(fraction.toFloat(), -24)
        else Math.scalb((fraction + 1024).toFloat(), exponent - 25)
        if (bits and 0x8000 != 0) -size else size
    }
}

/**
 * The picture of a JPEG without its tags, like `ImageDataHash` of ExifTool. It stays
 * the same when a photo is moved or tagged. Returns null if it's no JPEG.
 */
internal fun jpegPicture(data: ByteArray): String? {
    fun at(i: Int) = data[i].toInt() and 0xff
    if (data.size < 4 || at(0) != 0xff || at(1) != 0xd8 || at(2) != 0xff) return null
    val hash = MessageDigest.getInstance("MD5")
    var isEmpty = true
    // Where the data of the last marker starts, if it's part of the picture.
    var start = -1
    var position = 2
    while (true) {
        while (position < data.size && at(position) != 0xff) position++
        // There can be any number of 0xff in front of a marker.
        while (position < data.size && at(position) == 0xff) position++
        if (position >= data.size) break
        val marker = at(position)
        val hasNoLength = marker <= 0x01 || marker in 0xd0..0xda
        if (start >= 0 && hasNoLength) {
            hash.update(data, start, position - 1 - start)
            isEmpty = false
        }
        if (marker == 0xd9) break
        start = if (marker == 0x00 || marker == 0xda || marker in 0xd0..0xd7) position - 1 else -1
        position++
        if (!hasNoLength) {
            if (position + 2 > data.size) break
            position += (at(position) shl 8) + at(position + 1)
        }
    }
    return if (isEmpty) null else "md5:" + hash.digest().joinToString("") { "%02x".format(it) }
}
