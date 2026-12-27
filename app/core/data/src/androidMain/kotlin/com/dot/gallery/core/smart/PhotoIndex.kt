/*
 * SPDX-FileCopyrightText: 2026 Konkrad
 * SPDX-License-Identifier: Apache-2.0
 */

package com.dot.gallery.core.smart

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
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
import kotlin.math.sqrt

/**
 * The `photo-index.sqlite` that Photo Archive keeps in each folder with photos, and
 * that is synced between devices. The format is described in
 * https://github.com/Konkrad/photo-archive/blob/main/docs/index-format.md
 *
 * This only reads it, and adds vectors. What is in `files` is left to Photo Archive,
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

    /** Adds the vectors, and returns how many were new. */
    fun add(vectors: Map<String, FloatArray>): Int {
        repeat(MAX_TRIES) {
            val before = state()
            val copy = copy()
            try {
                val added = connect(copy).use { change(it, vectors) }
                if (added == 0) return 0
                if (publish(copy, before)) return added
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

        /** Those that there is a vector for. */
        val pictures: Set<String> = buildSet {
            connection.prepare(
                "SELECT picture FROM vectors JOIN models ON models.id = model WHERE name = ?"
            ).use {
                it.bindText(1, MODEL)
                while (it.step()) add(it.getText(0))
            }
        }

        fun vector(picture: String): FloatArray? = connection.prepare(
            "SELECT vector FROM vectors JOIN models ON models.id = model WHERE name = ? AND picture = ?"
        ).use {
            it.bindText(1, MODEL)
            it.bindText(2, picture)
            if (it.step()) decodeVector(it.getBlob(0)) else null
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

    private fun change(connection: SQLiteConnection, vectors: Map<String, FloatArray>): Int {
        // The copy is thrown away if this fails, and nothing may be next to it.
        connection.prepare("PRAGMA journal_mode = MEMORY").use { it.step() }
        connection.execSQL("BEGIN")
        connection.prepare("INSERT OR IGNORE INTO models (name, length) VALUES (?, ?)").use {
            it.bindText(1, MODEL)
            it.bindLong(2, LENGTH.toLong())
            it.step()
        }
        val model = connection.prepare("SELECT id FROM models WHERE name = ?").use {
            it.bindText(1, MODEL)
            check(it.step())
            it.getLong(0)
        }
        val before = connection.number("SELECT count(*) FROM vectors")
        connection.prepare("INSERT OR IGNORE INTO vectors (picture, model, vector) VALUES (?, ?, ?)").use {
            vectors.forEach { (picture, vector) ->
                it.bindText(1, picture)
                it.bindLong(2, model)
                it.bindBlob(3, encodeVector(vector))
                it.step()
                it.reset()
            }
        }
        val added = connection.number("SELECT count(*) FROM vectors") - before
        connection.execSQL("COMMIT")
        return added.toInt()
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

    private fun SQLiteConnection.number(sql: String): Long = prepare(sql).use {
        check(it.step())
        it.getLong(0)
    }

    companion object {
        const val NAME = "photo-index.sqlite"
        const val MODEL = "embeddinggemma-2-q4"
        const val LENGTH = 768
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
internal fun decodeVector(data: ByteArray): FloatArray? {
    if (data.size != PhotoIndex.LENGTH * 2) return null
    val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    return FloatArray(PhotoIndex.LENGTH) {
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
