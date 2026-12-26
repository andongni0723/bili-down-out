package cn.a10miaomiao.bilidown.common

import io.microshow.rxffmpeg.RxFFmpegInvoke
import kotlinx.coroutines.CancellationException
import java.io.IOException

object FFmpegRunner {

    /**
     * 执行FFmpeg命令，阻塞至执行结束。
     * 在首次进度回调前取消时，RxFFmpeg不会触发任何回调，因此以函数返回作为结束标志。
     * @throws IOException 执行失败
     * @throws CancellationException 被[cancel]取消
     */
    fun run(
        commands: Array<String>,
        onProgress: (progress: Int, progressTime: Long) -> Unit,
    ) {
        var isFinished = false
        var errorMessage: String? = null
        RxFFmpegInvoke.getInstance().runCommand(
            commands,
            object : RxFFmpegInvoke.IFFmpegListener {
                override fun onFinish() {
                    isFinished = true
                }

                override fun onProgress(progress: Int, progressTime: Long) {
                    onProgress(progress, progressTime)
                }

                override fun onCancel() = Unit

                override fun onError(message: String?) {
                    errorMessage = message ?: "unknown error"
                }
            },
        )
        errorMessage?.let { throw IOException(it) }
        if (!isFinished) {
            throw CancellationException("FFmpeg cancelled")
        }
    }

    fun cancel() {
        RxFFmpegInvoke.getInstance().exit()
    }
}
