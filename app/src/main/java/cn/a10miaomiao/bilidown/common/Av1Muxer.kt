package cn.a10miaomiao.bilidown.common

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

/**
 * RxFFmpeg 内置的 FFmpeg 不支持将 AV1 写入 MP4，AV1 视频改用系统 MediaMuxer 合并。
 */
object Av1Muxer {

    private const val MIME_AV1 = "video/av01"

    fun isAv1(videoFile: File): Boolean {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(videoFile.path)
            (0 until extractor.trackCount).any {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MIME_AV1
            }
        } catch (e: IOException) {
            false
        } finally {
            extractor.release()
        }
    }

    suspend fun merge(
        videoFile: File,
        audioFile: File,
        outFile: File,
        onProgress: (progress: Int, progressTime: Long) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            throw UnsupportedOperationException("AV1视频需要Android 14及以上才能导出")
        }
        val video = MediaExtractor()
        val audio = MediaExtractor()
        try {
            val videoFormat = video.selectTrack(videoFile, "video/")
            val audioFormat = audio.selectTrack(audioFile, "audio/")
            val muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val videoTrack = muxer.addTrack(videoFormat)
                val audioTrack = muxer.addTrack(audioFormat)
                muxer.start()
                writeSamples(
                    muxer,
                    mapOf(video to videoTrack, audio to audioTrack),
                    videoFormat.durationUs,
                    onProgress,
                )
                muxer.stop()
            } finally {
                muxer.release()
            }
        } finally {
            video.release()
            audio.release()
        }
    }

    // 分段MP4不一定带有时长
    private val MediaFormat.durationUs: Long?
        get() = if (containsKey(MediaFormat.KEY_DURATION)) getLong(MediaFormat.KEY_DURATION) else null

    private fun MediaExtractor.selectTrack(file: File, mimePrefix: String): MediaFormat {
        setDataSource(file.path)
        for (index in 0 until trackCount) {
            val format = getTrackFormat(index)
            if (format.getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true) {
                selectTrack(index)
                return format
            }
        }
        throw IOException("无法识别的媒体文件：${file.name}")
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private suspend fun writeSamples(
        muxer: MediaMuxer,
        tracks: Map<MediaExtractor, Int>,
        durationUs: Long?,
        onProgress: (progress: Int, progressTime: Long) -> Unit,
    ) {
        var buffer = ByteBuffer.allocateDirect(1024 * 1024)
        val info = MediaCodec.BufferInfo()
        var lastProgress = 0
        while (true) {
            coroutineContext.ensureActive()
            // 按时间顺序交错写入音视频
            val (extractor, track) = tracks.entries
                .filter { it.key.sampleTrackIndex >= 0 }
                .minByOrNull { it.key.sampleTime }
                ?: break
            val sampleSize = extractor.sampleSize.toInt()
            if (sampleSize > buffer.capacity()) {
                buffer = ByteBuffer.allocateDirect(sampleSize)
            }
            val size = extractor.readSampleData(buffer, 0)
            val isKeyFrame = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            info.set(
                0,
                size,
                extractor.sampleTime,
                if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
            )
            muxer.writeSampleData(track, buffer, info)

            if (durationUs != null && durationUs > 0) {
                val progress = (info.presentationTimeUs * 100 / durationUs).toInt().coerceIn(0, 100)
                if (progress > lastProgress) {
                    lastProgress = progress
                    onProgress(progress, info.presentationTimeUs)
                }
            }
            extractor.advance()
        }
    }
}
