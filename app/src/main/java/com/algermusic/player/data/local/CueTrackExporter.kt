package com.algermusic.player.data.local

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.algermusic.player.model.SongItem
import com.kyant.taglib.PropertyMap
import com.kyant.taglib.TagLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class CueExportResult(
    val fileName: String,
    val displayPath: String,
    val contentUri: String,
    val sizeBytes: Long
)

/**
 * 本地 CUE 整轨单曲一键无损导出器（方案 A：MediaExtractor + MediaCodec 解码 [clipStartMs, clipEndMs] 为标准无损 WAV）：
 * - 零新增三方原生库体积
 * - 精准按起止时间戳裁剪输出无损 PCM WAV（含 44 字节 RIFF/WAVE 头）
 * - 使用 TagLib 回写歌名 / 歌手 / 专辑元数据
 * - 保存至公共目录 Music/AlgerMusic/CUE分轨导出/
 */
class CueTrackExporter(
    private val context: Context,
    private val settingsRepo: SettingsRepository
) {
    companion object {
        private const val EXPORT_SUBFOLDER = "AlgerMusic/CUE分轨导出"
        private const val DECODE_TIMEOUT_US = 15_000L

        fun buildWavHeader(
            pcmDataSize: Long,
            sampleRate: Int,
            channels: Int,
            bitsPerSample: Int = 16
        ): ByteArray {
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val totalDataLen = pcmDataSize + 36L
            val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(totalDataLen.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16) // PCM fmt chunk size
            buf.putShort(1) // AudioFormat = 1 (PCM)
            buf.putShort(channels.toShort())
            buf.putInt(sampleRate)
            buf.putInt(byteRate)
            buf.putShort(blockAlign.toShort())
            buf.putShort(bitsPerSample.toShort())
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(pcmDataSize.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            return buf.array()
        }
    }

    suspend fun exportTrackToLosslessWav(song: SongItem): Result<CueExportResult> = withContext(Dispatchers.IO) {
        runCatching {
            val uriStr = song.localContentUri?.takeIf { it.isNotBlank() }
                ?: song.localFilePath?.takeIf { File(it).exists() }?.let { Uri.fromFile(File(it)).toString() }
                ?: throw IllegalStateException("未找到源整轨音频文件")

            val startUs = song.clipStartMs.coerceAtLeast(0L) * 1000L
            val endUs = song.clipEndMs?.takeIf { it > song.clipStartMs }?.times(1000L) ?: Long.MAX_VALUE

            val tempFile = File(settingsRepo.downloadTempDir, "cue_export_${System.currentTimeMillis()}.wav")
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null

            try {
                val uri = Uri.parse(uriStr)
                if (uri.scheme.equals("file", ignoreCase = true) && !uri.path.isNullOrBlank()) {
                    extractor.setDataSource(uri.path!!)
                } else {
                    extractor.setDataSource(context, uri, null)
                }

                var audioTrackIndex = -1
                var audioFormat: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("audio/", ignoreCase = true)) {
                        audioTrackIndex = i
                        audioFormat = fmt
                        break
                    }
                }
                if (audioTrackIndex < 0 || audioFormat == null) {
                    throw IllegalStateException("源文件中未找到可解码的音频轨")
                }

                extractor.selectTrack(audioTrackIndex)
                val mime = audioFormat.getString(MediaFormat.KEY_MIME)
                    ?: throw IllegalStateException("无法识别音频编码类型")
                var sampleRate = audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var channelCount = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

                if (startUs > 0L) {
                    extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                }

                codec = MediaCodec.createDecoderByType(mime)
                codec.configure(audioFormat, null, null, 0)
                codec.start()

                var pcmBytesWritten = 0L
                val bufferInfo = MediaCodec.BufferInfo()
                var sawInputEos = false
                var sawOutputEos = false

                FileOutputStream(tempFile).use { fos ->
                    // 先写入 44 字节占位 WAV 头
                    fos.write(ByteArray(44))

                    while (!sawOutputEos) {
                        if (!sawInputEos) {
                            val inIdx = codec.dequeueInputBuffer(DECODE_TIMEOUT_US)
                            if (inIdx >= 0) {
                                val inBuf = codec.getInputBuffer(inIdx)!!
                                val sampleSize = extractor.readSampleData(inBuf, 0)
                                val sampleTimeUs = extractor.sampleTime
                                if (sampleSize < 0 || sampleTimeUs > endUs + 500_000L) {
                                    codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    sawInputEos = true
                                } else {
                                    codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                                    extractor.advance()
                                }
                            }
                        }

                        val outIdx = codec.dequeueOutputBuffer(bufferInfo, DECODE_TIMEOUT_US)
                        when {
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val outFmt = codec.outputFormat
                                if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                    sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                }
                                if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                    channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                }
                            }
                            outIdx >= 0 -> {
                                val outBuf = codec.getOutputBuffer(outIdx)
                                val ptsUs = bufferInfo.presentationTimeUs
                                if (outBuf != null && bufferInfo.size > 0 && ptsUs >= startUs && ptsUs <= endUs) {
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    val chunk = ByteArray(bufferInfo.size)
                                    outBuf.get(chunk)
                                    fos.write(chunk)
                                    pcmBytesWritten += chunk.size
                                }
                                codec.releaseOutputBuffer(outIdx, false)
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || ptsUs >= endUs) {
                                    sawOutputEos = true
                                }
                            }
                        }
                    }
                }

                if (pcmBytesWritten <= 0L) {
                    throw IllegalStateException("未能解码出有效 PCM 数据（该容器可能需先转换为 FLAC/WAV）")
                }

                // 回填准确 WAV 头
                RandomAccessFile(tempFile, "rw").use { raf ->
                    raf.seek(0L)
                    raf.write(buildWavHeader(pcmBytesWritten, sampleRate, channelCount, 16))
                }

                // TagLib 写入基础标签
                runCatching {
                    android.os.ParcelFileDescriptor.open(
                        tempFile,
                        android.os.ParcelFileDescriptor.MODE_READ_WRITE
                    ).use { pfd ->
                        val props = PropertyMap()
                        props["TITLE"] = arrayOf(song.name)
                        props["ARTIST"] = arrayOf(song.artistText)
                        props["ALBUM"] = arrayOf(song.albumText)
                        TagLib.savePropertyMap(pfd.dup().detachFd(), props)
                    }
                }

                val trackPrefix = song.cueTrackNumber?.let { "${it.toString().padStart(2, '0')} - " }.orEmpty()
                val safeBase = sanitize("$trackPrefix${song.artistText} - ${song.name}")
                val fileName = "$safeBase.wav"
                publishWav(tempFile, fileName)
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { extractor.release() }
                runCatching { tempFile.delete() }
            }
        }
    }

    private fun publishWav(sourceFile: File, fileName: String): CueExportResult {
        val fileSize = sourceFile.length()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val relPath = "${Environment.DIRECTORY_MUSIC}/$EXPORT_SUBFOLDER"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("无法创建 MediaStore 导出文件")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("无法写入导出音频流")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return CueExportResult(
                fileName = fileName,
                displayPath = "/$relPath/$fileName",
                contentUri = uri.toString(),
                sizeBytes = fileSize
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), EXPORT_SUBFOLDER)
                .apply { mkdirs() }
            val dest = File(dir, fileName)
            sourceFile.copyTo(dest, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf("audio/wav"), null)
            return CueExportResult(
                fileName = fileName,
                displayPath = dest.absolutePath,
                contentUri = Uri.fromFile(dest).toString(),
                sizeBytes = fileSize
            )
        }
    }

    private fun sanitize(raw: String): String =
        raw.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().ifBlank { "CUE_Track_${System.currentTimeMillis() / 1000L}" }
}
