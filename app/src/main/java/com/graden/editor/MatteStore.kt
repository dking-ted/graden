package com.graden.editor

import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Mattes kept on the phone: one 8-bit see-through picture per frame of a clip (255 is kept, 0 is cut out), each squeezed
 * on its own so any frame can be read without the rest. A matte is named by an id; the clip only stores the id.
 *
 * File layout: magic, width, height, frame count, then the frames' packed bytes, then the index (time, place, length per
 * frame), then where the index starts. The index is written last, so a matte that was cut short is never mistaken for a
 * whole one.
 */
object MatteStore {
    @Volatile var root: File? = null
    private val readers = HashMap<String, MatteReader>()

    fun init(dir: File) { root = File(dir, "mattes").apply { mkdirs() } }

    fun file(id: String): File? = root?.let { File(it, "$id.gmt") }

    fun exists(id: String): Boolean = id.isNotEmpty() && file(id)?.isFile == true

    @Synchronized fun reader(id: String): MatteReader? {
        if (id.isEmpty()) return null
        readers[id]?.let { return it }
        val f = file(id)?.takeIf { it.isFile } ?: return null
        return runCatching { MatteReader(f) }.getOrNull()?.also { readers[id] = it }
    }

    @Synchronized fun forget(id: String) { readers.remove(id)?.close() }

    @Synchronized fun delete(id: String) {
        forget(id)
        file(id)?.delete()
    }

    /** A fresh id for a clip's matte of [kind] ("raw" for what the AI made, "sel" for what the person chose from it). */
    fun idFor(clipId: Long, kind: String) = "c${clipId}_$kind"

    /** Total size of every saved matte, in bytes. */
    fun bytes(): Long = root?.listFiles()?.sumOf { it.length() } ?: 0L
}

/** Writes one matte frame by frame, in time order. */
class MatteWriter(private val target: File, val width: Int, val height: Int) {
    private val part = File(target.path + ".part")
    private val out = DataOutputStream(BufferedOutputStream(FileOutputStream(part), 1 shl 16))
    private val times = ArrayList<Long>()
    private val places = ArrayList<Long>()
    private val sizes = ArrayList<Int>()
    private var at = 16L
    private val deflater = Deflater(Deflater.BEST_SPEED)
    private var buf = ByteArray(1 shl 16)
    private var closed = false

    init {
        out.writeInt(MAGIC); out.writeInt(width); out.writeInt(height); out.writeInt(0)
    }

    /** Adds the frame at source time [us]; [alpha] is [width] × [height] bytes, rows top to bottom. */
    fun add(us: Long, alpha: ByteArray) {
        require(alpha.size == width * height) { "Matte frame is the wrong size" }
        deflater.reset()
        deflater.setInput(alpha)
        deflater.finish()
        var n = 0
        while (!deflater.finished()) {
            if (n == buf.size) buf = buf.copyOf(buf.size * 2)
            n += deflater.deflate(buf, n, buf.size - n)
        }
        out.write(buf, 0, n)
        times += us; places += at; sizes += n
        at += n
    }

    val count: Int get() = times.size

    fun finish() {
        if (closed) return
        closed = true
        val index = at
        for (i in times.indices) { out.writeLong(times[i]); out.writeLong(places[i]); out.writeInt(sizes[i]) }
        out.writeLong(index)
        out.writeInt(times.size)
        out.flush(); out.close()
        deflater.end()
        // The frame count sits in the header too, for a quick look.
        RandomAccessFile(part, "rw").use { it.seek(12); it.writeInt(times.size) }
        MatteStore.forget(target.nameWithoutExtension)
        target.delete()
        if (!part.renameTo(target)) { part.copyTo(target, overwrite = true); part.delete() }
    }

    /** Gives up: nothing is kept. */
    fun abort() {
        if (closed) return
        closed = true
        runCatching { out.close() }
        deflater.end()
        part.delete()
    }

    companion object { const val MAGIC = 0x474D5431 }
}

/** Reads a matte written by [MatteWriter]: by frame number or by source time. Safe to use from several threads. */
class MatteReader(private val file: File) {
    val width: Int
    val height: Int
    val count: Int
    val times: LongArray
    private val places: LongArray
    private val sizes: IntArray
    private val raf = RandomAccessFile(file, "r")
    private val inflater = Inflater()
    private val kept = object : LinkedHashMap<Int, ByteArray>(8, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Int, ByteArray>?) = size > 6
    }

    init {
        if (raf.length() < 28) throw java.io.IOException("Matte file is too short")
        raf.seek(0)
        if (raf.readInt() != MatteWriter.MAGIC) throw java.io.IOException("Not a matte file")
        width = raf.readInt(); height = raf.readInt(); raf.readInt()
        raf.seek(raf.length() - 12)
        val index = raf.readLong()
        count = raf.readInt()
        if (count < 0 || index < 16 || index + count * 20L + 12 != raf.length()) throw java.io.IOException("Matte index is damaged")
        times = LongArray(count); places = LongArray(count); sizes = IntArray(count)
        raf.seek(index)
        val raw = ByteArray(count * 20)
        raf.readFully(raw)
        val b = java.nio.ByteBuffer.wrap(raw)
        for (i in 0 until count) { times[i] = b.getLong(); places[i] = b.getLong(); sizes[i] = b.getInt() }
    }

    /** The frame whose time is closest to [us]. */
    fun nearest(us: Long): Int {
        if (count == 0) return -1
        var lo = 0; var hi = count - 1
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (times[mid] < us) lo = mid + 1 else hi = mid
        }
        if (lo > 0 && us - times[lo - 1] <= times[lo] - us) lo--
        return lo
    }

    /** Frame [i]'s picture: [width] × [height] bytes. The array is shared: do not change it. */
    @Synchronized fun frame(i: Int): ByteArray {
        kept[i]?.let { return it }
        val z = ByteArray(sizes[i])
        raf.seek(places[i]); raf.readFully(z)
        val out = ByteArray(width * height)
        inflater.reset()
        inflater.setInput(z)
        var n = 0
        while (n < out.size) {
            val got = inflater.inflate(out, n, out.size - n)
            if (got == 0 && (inflater.finished() || inflater.needsInput())) break
            n += got
        }
        kept[i] = out
        return out
    }

    @Synchronized fun close() { runCatching { raf.close() }; inflater.end() }
}
