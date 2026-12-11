package com.edgecam.camera.hdr

import android.util.Size
import com.edgecam.camera.DngWriter
import com.edgecam.core.BurstStore
import java.io.File
import java.time.LocalDateTime

/** The folder path of spec section 7: a shot written as a burst folder the pipeline loads. */
object HdrBurstWriter {
    /**
     * Writes frame_NN.dng (DngWriter.writePixels with each frame's RingPayload.result) and burst.json (file names filled)
     * into store.newBurstFolder(now); calls store.requireSpace first. Returns the folder. Does not release the frames.
     * On failure the half-written folder is deleted and the error rethrown.
     */
    fun write(shot: Shot, store: BurstStore, now: LocalDateTime): File {
        val m = shot.manifest
        val size = Size(m.width, m.height)
        store.requireSpace(shot.frames.size, m.width.toLong() * m.height * 2)
        val folder = store.newBurstFolder(now)
        try {
            val entries = shot.frames.mapIndexed { i, frame ->
                val file = store.frameFile(folder, i)
                DngWriter.writePixels(file, shot.characteristics, frame.payload.result, size, frame.buffer)
                frame.payload.entry.copy(file = file.name)
            }
            store.writeManifest(folder, m.copy(frames = entries))
            return folder
        } catch (t: Throwable) {
            folder.deleteRecursively()
            throw t
        }
    }
}
