package com.xavi.rbmeta

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.net.Uri
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Escribe el audio en disco según llega y al final lo publica como .wav. */
class WavRecorder(private val context: Context) {
    private val name = "Reunion_" +
        SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date()) + ".wav"
    private val tmp = File(context.filesDir, name)
    private val out = RandomAccessFile(tmp, "rw").apply { write(ByteArray(44)) }

    fun add(buffer: ByteBuffer) {
        val copy = buffer.duplicate()
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        out.write(bytes)
    }

    /** Devuelve null si no llegó audio. */
    fun finish(): Uri? {
        val size = (out.length() - 44).toInt()
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
        h.putInt(16).putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2)
        h.putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
        out.seek(0)
        out.write(h.array())
        out.close()
        if (size <= 0) {
            tmp.delete()
            return null
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/wav")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Music/RBMeta")
        }
        val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("No se pudo guardar el audio")
        context.contentResolver.openOutputStream(uri)!!.use { o -> tmp.inputStream().use { it.copyTo(o) } }
        tmp.delete()
        return uri
    }
}

/** Fotograma YUV I420 a imagen, para la vista previa. */
fun toBitmap(buffer: ByteBuffer, width: Int, height: Int): Bitmap? {
    val src = buffer.duplicate()
    val size = width * height
    if (src.remaining() < size * 3 / 2) return null
    val i420 = ByteArray(size * 3 / 2)
    src.get(i420)
    val nv21 = ByteArray(i420.size)
    System.arraycopy(i420, 0, nv21, 0, size)
    for (i in 0 until size / 4) {
        nv21[size + i * 2] = i420[size + size / 4 + i]
        nv21[size + i * 2 + 1] = i420[size + i]
    }
    val jpeg = ByteArrayOutputStream()
    YuvImage(nv21, ImageFormat.NV21, width, height, null)
        .compressToJpeg(Rect(0, 0, width, height), 75, jpeg)
    return BitmapFactory.decodeByteArray(jpeg.toByteArray(), 0, jpeg.size())
}
