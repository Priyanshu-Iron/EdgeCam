package com.edgecam.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class InsufficientSpaceException(val neededBytes: Long, val availableBytes: Long) :
    Exception("Need $neededBytes bytes, only $availableBytes available")

class BurstStore(private val root: File, private val usableSpace: () -> Long = { nearestExisting(root).usableSpace }) {

    /** Throws [InsufficientSpaceException] unless there is room for the frames plus a 10% margin. */
    fun requireSpace(frameCount: Int, bytesPerFrame: Long) {
        val raw = frameCount.toLong() * bytesPerFrame
        val needed = (raw * 11 + 9) / 10
        val available = usableSpace()
        if (available < needed) throw InsufficientSpaceException(needed, available)
    }

    /** Creates `root/yyyy-MM-dd_HH-mm-ss`, or with `_2`, `_3`, ... appended if that name is taken. */
    @Synchronized
    fun newBurstFolder(now: LocalDateTime): File {
        Files.createDirectories(root.toPath())
        val base = now.format(FOLDER_FORMAT)
        var suffix = 1
        while (true) {
            val folder = File(root, if (suffix == 1) base else "${base}_$suffix")
            try {
                Files.createDirectory(folder.toPath())
                return folder
            } catch (e: FileAlreadyExistsException) {
                suffix++
            }
        }
    }

    fun frameFile(folder: File, index: Int): File = File(folder, "frame_${pad(index)}.dng")

    /** Writes [map] as little-endian float32 to `shading_NN.bin` and returns the file name. */
    fun writeShading(folder: File, index: Int, map: FloatArray): String {
        val name = "shading_${pad(index)}.bin"
        val buffer = ByteBuffer.allocate(map.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(map)
        File(folder, name).writeBytes(buffer.array())
        return name
    }

    fun writeManifest(folder: File, manifest: BurstManifest) {
        writeAtomically(File(folder, "burst.json"), BurstManifestJson.encode(manifest))
    }

    private fun pad(index: Int) = index.toString().padStart(2, '0')

    private companion object {
        val FOLDER_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")
    }
}

/** [file] or its nearest existing ancestor: File.usableSpace is 0 for a path that does not exist yet. */
private fun nearestExisting(file: File): File =
    generateSequence(file.absoluteFile) { it.parentFile }.firstOrNull { it.exists() } ?: file

/** Writes [text] to a temp file beside [target], then moves it over the target (atomically where supported). */
internal fun writeAtomically(target: File, text: String) {
    val temp = File(target.parentFile, target.name + ".tmp")
    temp.writeText(text)
    try {
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        temp.delete()
    }
}
