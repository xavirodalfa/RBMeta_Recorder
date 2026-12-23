package com.xavi.rbmeta

import android.content.ContentValues
import android.content.Context
import android.media.*
import android.net.Uri
import android.provider.MediaStore
import com.meta.wearable.dat.camera.types.VideoFrame
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val SAMPLE_RATE = 16000

/** Graba vídeo HEVC + audio PCM y genera un .mp4 con sonido y un .wav. */
class Recorder(private val context: Context) {
    private val id = System.currentTimeMillis()
    private val videoTmp = File(context.cacheDir, "v_$id.mp4")
    private val wav = File(context.cacheDir, "a_$id.wav")
    private val wavOut = RandomAccessFile(wav, "rw").apply { write(ByteArray(44)) }
    private var muxer: MediaMuxer? = null
    private var track = 0
    private var firstVideoUs = -1L
    private var lastVideoUs = -1L
    @Volatile private var firstAudioUs = -1L

    fun addAudio(buffer: ByteBuffer, ptsUs: Long) {
        if (firstAudioUs < 0) firstAudioUs = ptsUs
        val copy = buffer.duplicate()
        val bytes = ByteArray(copy.remaining())
        copy.get(bytes)
        wavOut.write(bytes)
    }

    fun addVideo(frame: VideoFrame) {
        val copy = frame.buffer.duplicate()
        val data = ByteArray(copy.remaining())
        copy.get(data)
        val nals = nalUnits(data)

        if (muxer == null) {
            // VPS(32), SPS(33) y PPS(34): necesarios para abrir el MP4
            val config = ByteArrayOutputStream()
            nals.filter { it.type in 32..34 }.forEach { config.write(data, it.start, it.end - it.start) }
            if (config.size() == 0) return
            val format = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_HEVC, frame.width, frame.height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(config.toByteArray()))
            muxer = MediaMuxer(videoTmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also {
                track = it.addTrack(format)
                it.start()
            }
        }
        if (nals.none { it.type < 32 }) return // solo configuración
        val key = nals.any { it.type in 16..21 }
        if (firstVideoUs < 0) {
            if (!key) return // el vídeo debe empezar en un fotograma clave
            firstVideoUs = frame.presentationTimeUs
        }
        var pts = frame.presentationTimeUs - firstVideoUs
        if (pts <= lastVideoUs) pts = lastVideoUs + 1
        lastVideoUs = pts
        val info = MediaCodec.BufferInfo()
        info.set(0, data.size, pts, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        muxer?.writeSampleData(track, ByteBuffer.wrap(data), info)
    }

    /** Llamar cuando ya no lleguen más datos. Devuelve el mensaje para el usuario. */
    fun finish(): String {
        val pcmSize = (wavOut.length() - 44).toInt()
        writeWavHeader(pcmSize)
        wavOut.close()
        val hasVideo = lastVideoUs >= 0
        runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        try {
            val saved = mutableListOf<String>()
            if (pcmSize > 0) {
                publish(wav, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    "RBMeta_$id.wav", "audio/wav", "Music/RBMeta")
                saved += "WAV en Música/RBMeta"
            }
            if (hasVideo) {
                val result = if (pcmSize > 0) runCatching { merge() }.getOrDefault(videoTmp) else videoTmp
                publish(result, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    "RBMeta_$id.mp4", "video/mp4", "Movies/RBMeta")
                saved += "vídeo en Películas/RBMeta"
                if (result != videoTmp) result.delete()
            }
            return if (saved.isEmpty()) "No se recibieron datos" else "Guardado: ${saved.joinToString(" y ")}"
        } finally {
            videoTmp.delete()
            wav.delete()
        }
    }

    private fun writeWavHeader(size: Int) {
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
        h.putInt(16).putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2)
        h.putShort(2).putShort(16).put("data".toByteArray()).putInt(size)
        wavOut.seek(0)
        wavOut.write(h.array())
    }

    /** Convierte el WAV a AAC y lo une al vídeo. */
    private fun merge(): File {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val wanted = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 64000)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        codec.configure(wanted, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val chunks = mutableListOf<Pair<ByteArray, Long>>()
        var audioFormat: MediaFormat? = null
        val offset = if (firstAudioUs >= 0 && firstVideoUs >= 0) maxOf(0L, firstAudioUs - firstVideoUs) else 0L
        wav.inputStream().use { input ->
            input.skip(44)
            val pcm = ByteArray(2048)
            var bytesRead = 0L
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = input.read(pcm)
                        val pts = offset + bytesRead * 1_000_000 / (SAMPLE_RATE * 2)
                        if (n <= 0) {
                            codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.getInputBuffer(i)!!.put(pcm, 0, n)
                            codec.queueInputBuffer(i, 0, n, pts, 0)
                            bytesRead += n
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) audioFormat = codec.outputFormat
                if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val out = codec.getOutputBuffer(o)!!
                        out.position(info.offset)
                        val bytes = ByteArray(info.size)
                        out.get(bytes)
                        chunks += bytes to info.presentationTimeUs
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        }
        codec.stop()
        codec.release()

        val result = File(context.cacheDir, "m_$id.mp4")
        val extractor = MediaExtractor().apply { setDataSource(videoTmp.path); selectTrack(0) }
        val out = MediaMuxer(result.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val videoTrack = out.addTrack(extractor.getTrackFormat(0))
        val audioTrack = out.addTrack(audioFormat!!)
        out.start()
        val buffer = ByteBuffer.allocate(2 * 1024 * 1024)
        val info = MediaCodec.BufferInfo()
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val key = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            info.set(0, size, extractor.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            out.writeSampleData(videoTrack, buffer, info)
            extractor.advance()
        }
        for ((bytes, pts) in chunks) {
            info.set(0, bytes.size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            out.writeSampleData(audioTrack, ByteBuffer.wrap(bytes), info)
        }
        out.stop()
        out.release()
        extractor.release()
        return result
    }

    private fun publish(file: File, collection: Uri, name: String, mime: String, folder: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        }
        val uri = context.contentResolver.insert(collection, values) ?: error("No se pudo guardar $name")
        context.contentResolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    private class Nal(val start: Int, val end: Int, val type: Int)

    private fun nalUnits(d: ByteArray): List<Nal> {
        val starts = mutableListOf<Pair<Int, Int>>() // inicio del prefijo, inicio del NAL
        var i = 0
        while (i + 3 < d.size) {
            if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                val prefix = if (i > 0 && d[i - 1].toInt() == 0) i - 1 else i
                starts += prefix to i + 3
                i += 3
            } else i++
        }
        return starts.mapIndexed { n, (prefix, body) ->
            val end = if (n + 1 < starts.size) starts[n + 1].first else d.size
            Nal(prefix, end, (d[body].toInt() shr 1) and 0x3F)
        }
    }
}
