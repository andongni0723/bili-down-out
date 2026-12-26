package cn.a10miaomiao.bilidown.shizuku.service

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cn.a10miaomiao.bilidown.callback.ProgressCallback
import cn.a10miaomiao.bilidown.entity.VideoOutInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * 使用真实的 FFmpeg native 库导出 B 站 DASH 缓存（video.m4s + audio.m4s）。
 * 注意：native 崩溃会直接结束测试进程。
 */
@RunWith(AndroidJUnit4::class)
class UserServiceExportTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val workDir = File(instrumentation.targetContext.cacheDir, "export-test")

    @Test
    fun exportsAv1VideoWithAacAudio() = assertExportKeepsBothTracks("video_av1.m4s", "video/av01")

    @Test
    fun exportsH264VideoWithAacAudio() = assertExportKeepsBothTracks("video_h264.m4s", "video/avc")

    @Test
    fun exportsHevcVideoWithAacAudio() = assertExportKeepsBothTracks("video_hevc.m4s", "video/hevc")

    private fun assertExportKeepsBothTracks(videoAsset: String, videoMime: String) {
        val entryDir = createCacheEntry(videoAsset, "audio_aac.m4s")
        val outFile = File(workDir, "out.mp4")

        assertEquals("finished", export(entryDir, outFile))
        assertEquals(setOf(videoMime, "audio/mp4a-latm"), trackMimes(outFile))
    }

    private fun createCacheEntry(videoAsset: String, audioAsset: String): File {
        workDir.deleteRecursively()
        val entryDir = File(workDir, "c_1")
        val mediaDir = File(entryDir, "80").apply { mkdirs() }
        File(entryDir, "entry.json").writeText(
            """{"media_type":2,"has_dash_audio":true,"is_completed":true,"total_bytes":1,
                "downloaded_bytes":1,"title":"t","type_tag":"80","cover":"","video_quality":80,
                "prefered_video_quality":80,"guessed_total_bytes":0,"total_time_milli":2000,
                "danmaku_count":0,"time_update_stamp":0,"time_create_stamp":0,"avid":1}"""
        )
        copyAsset(videoAsset, File(mediaDir, "video.m4s"))
        copyAsset(audioAsset, File(mediaDir, "audio.m4s"))
        return entryDir
    }

    private fun copyAsset(name: String, target: File) {
        instrumentation.context.assets.open("media/$name").use { input ->
            target.outputStream().use { input.copyTo(it) }
        }
    }

    private fun export(entryDir: File, outFile: File): String {
        val result = CompletableFuture<String>()
        val callback = object : ProgressCallback.Stub() {
            override fun onStart(info: VideoOutInfo?) = Unit
            override fun onProgress(info: VideoOutInfo?, progress: Int, progressTime: Long) = Unit
            override fun onFinish(info: VideoOutInfo?) { result.complete("finished") }
            override fun onCancel(info: VideoOutInfo?) { result.complete("cancelled") }
            override fun onError(info: VideoOutInfo?, message: String?) { result.complete("error: $message") }
        }
        assertNull(UserService().exportBiliVideo(entryDir.path, outFile.path, callback))
        return result.get(20, TimeUnit.SECONDS)
    }

    private fun trackMimes(file: File): Set<String?> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            return (0 until extractor.trackCount)
                .map { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }
                .toSet()
        } finally {
            extractor.release()
        }
    }
}
