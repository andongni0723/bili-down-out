package cn.a10miaomiao.bilidown.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import cn.a10miaomiao.bilidown.BiliDownApp
import cn.a10miaomiao.bilidown.common.Av1Muxer
import cn.a10miaomiao.bilidown.common.BiliEntryJsonParser
import cn.a10miaomiao.bilidown.common.CommandUtil
import cn.a10miaomiao.bilidown.common.FFmpegRunner
import cn.a10miaomiao.bilidown.common.copyToCancellable
import cn.a10miaomiao.bilidown.common.file.MiaoDocumentFile
import cn.a10miaomiao.bilidown.db.AppDatabase
import cn.a10miaomiao.bilidown.db.dao.OutRecord
import cn.a10miaomiao.bilidown.entity.BiliDownloadEntryInfo
import cn.a10miaomiao.bilidown.shizuku.util.RemoteServiceUtil
import cn.a10miaomiao.bilidown.state.AppState
import cn.a10miaomiao.bilidown.state.TaskStatus
import io.microshow.rxffmpeg.RxFFmpegCommandList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.coroutines.CoroutineContext

class BiliDownService :
    Service(),
    CoroutineScope {

    companion object {
        private const val TAG = "DownloadService"
        private val channel = Channel<BiliDownService>()
        private var _instance: BiliDownService? = null

        // 应用退到后台后系统会销毁本Service，导出任务不随之中断，因此相关状态保存在这里
        private val exportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var exportJob: Job? = null

        // 不为null时，当前任务在Shizuku用户服务进程中执行
        @Volatile
        private var remoteOutFile: File? = null

        @Volatile
        private var isCancelRequested = false

//        val instance get() = _instance

        suspend fun getService(context: Context): BiliDownService {
            _instance?.let { return it }
            startService(context)
            return channel.receive().also {
                _instance = it
            }
        }

        fun startService(context: Context) {
            val intent = Intent(context, BiliDownService::class.java)
            context.startService(intent)
        }

        private fun onExportProcessDied(appState: AppState) {
            val outFile = remoteOutFile ?: return
            val status = appState.taskStatus.value
            if (status is TaskStatus.InIdle || status is TaskStatus.Error) {
                return
            }
            outFile.delete()
            appState.putTaskStatus(
                if (isCancelRequested) {
                    TaskStatus.InIdle
                } else {
                    TaskStatus.Error(status, "导出进程意外终止")
                }
            )
        }
    }

    private lateinit var appDatabase: AppDatabase
    private lateinit var appState: AppState

    private var job: Job = Job()
    override val coroutineContext: CoroutineContext
        get() = Dispatchers.IO + job

    private val myProgressCallback by lazy {
        MyProgressCallback(this@BiliDownService, appState)
    }

    override fun onCreate() {
        super.onCreate()
        val biliDownApp = application as BiliDownApp
        appDatabase = biliDownApp.database
        appState = biliDownApp.state
        job = Job()
        val appState = appState
        RemoteServiceUtil.onUserServiceDied = {
            // 等Shizuku清理完旧连接后再处理，否则下一个任务会绑定到旧连接
            Handler(Looper.getMainLooper()).post { onExportProcessDied(appState) }
        }
        launch {
            if (appState.taskStatus.value is TaskStatus.InIdle) {
                removeInterruptedRecords()
            }
            channel.send(this@BiliDownService)
            appState.taskStatus.collect {
                if (it is TaskStatus.InIdle) {
                    // 空闲状态，进行下一个任务
                    val waitRecords = appDatabase.outRecordDao()
                        .getAllByStatus(OutRecord.STATUS_WAIT)
                    if (waitRecords.isNotEmpty()) {
                        startTask(waitRecords.first())
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        job.cancel()
        _instance = null
    }

    suspend fun exportBiliVideo(
        entryDirPath: String,
        outFile: File,
    ): Boolean {
        val taskStatus = appState.taskStatus.value
        val shizukuState = appState.shizukuState.value
        if (taskStatus != TaskStatus.InIdle && taskStatus !is TaskStatus.Error) {
            toast("有视频正在导出中，请稍后再试")
            return false
        }

        val t = appDatabase.outRecordDao().findByPath(entryDirPath)
        if (t != null && t.status == OutRecord.STATUS_SUCCESS) {
            toast("此视频已导出")
            return false
        }
        isCancelRequested = false
        remoteOutFile = null
        // 使用Shizuku
        if (shizukuState.isEnabled) {
            val shizukuUserService = try {
                RemoteServiceUtil.getUserService()
            } catch (e: TimeoutCancellationException) {
                e.printStackTrace()
                toast("Shizuku连接超时！")
                return false
            }
            remoteOutFile = outFile
            val errorMessage = shizukuUserService.exportBiliVideo(
                entryDirPath,
                outFile.path,
                myProgressCallback,
            )
            if (errorMessage != null) {
                toast(errorMessage)
                return false
            }
            return true
        }

        // 使用DocumentFile
        if (entryDirPath.startsWith("content:")) {
            return copyAndExportBiliVideo(entryDirPath, outFile)
        }

        // 使用Java File API正常导出
        val entryDirFile = File(entryDirPath)
        val entryJsonFile = File(entryDirPath, "entry.json")
        val entry = BiliEntryJsonParser.parseOrNull(entryJsonFile.readText())
            ?: run {
                toast("entry.json 文件为空或已损坏")
                return false
            }

        val videoDirPath = entryDirPath + "/" + entry.videoDirName
        val videoDir = File(videoDirPath)
        if (!videoDir.exists() || !videoDir.isDirectory) {
            val videoFile = entryDirFile.listFiles().find {
                it.isFile && it.name.startsWith(entry.videoDirName)
                        && it.name.endsWith(".mp4")
            }
            if (videoFile == null) {
                toast("找不到视频文件夹：${entry.videoDirName}")
                return false
            }
            // 直接复制mp4文件
            appState.putTaskStatus(
                TaskStatus.Copying(
                    name = entry.name,
                    entryDirPath = entryDirPath,
                    cover = entry.cover,
                    progress = 0f,
                )
            )
            launchExport(outFile) {
                copyFile(videoFile, outFile)
            }
            return true
        }
//        val videoIndexJsonFile = File(videoDirPath, "index.json")
//        if (!videoIndexJsonFile.exists()) {
//            toast("缓存文件丢失，请重新缓存")
//            return false
//        }
//        val videoIndexJson = videoIndexJsonFile.readText()
        if (entry.media_type == 1) {
            // 多段blv(flv)视频
            val blvFiles = mutableListOf<File>()
            var blvIndex = 0
            while (true) {
                val file = File(videoDir, "/${blvIndex}.blv")
                if (file.exists()) {
                    blvFiles.add(file)
                    blvIndex++
                } else {
                    break
                }
            }
            if (blvFiles.isEmpty()) {
                toast("找不到视频文件：0.blv")
                return false
            }
            appState.putTaskStatus(
                TaskStatus.InProgress(
                    name = entry.name,
                    entryDirPath = entryDirPath,
                    cover = entry.cover,
                    progress = 0f
                )
            )
            launchExport(outFile) {
                mergerVideos(blvFiles, outFile)
            }
            return true
        } else {
            val videoFile = File(videoDir, "video.m4s")
            val audioFile = File(videoDir, "audio.m4s")
            if (!videoFile.exists()) {
                toast("找不到视频文件")
                return false
            }
            if (!audioFile.exists()) {
                appState.putTaskStatus(
                    TaskStatus.Copying(
                        name = entry.name,
                        entryDirPath = entryDirPath,
                        cover = entry.cover,
                        progress = 0f,
                    )
                )
                launchExport(outFile) {
                    copyFile(videoFile, outFile)
                }
                return true
            }
            appState.putTaskStatus(
                TaskStatus.InProgress(
                    name = entry.name,
                    entryDirPath = entryDirPath,
                    cover = entry.cover,
                    progress = 0f,
                )
            )
            launchExport(outFile) {
                mergerVideoAndAudio(videoFile, audioFile, outFile)
            }
            return true
        }
    }

    /**
     * 复制并导出
     */
    suspend fun copyAndExportBiliVideo(
        entryDirPath: String,
        outFile: File,
    ): Boolean {
        val entryDirFile = DocumentFile.fromTreeUri(this, Uri.parse(entryDirPath))!!
        val entryJsonFile = MiaoDocumentFile(this, entryDirFile, "/entry.json")
        val entry = BiliEntryJsonParser.parseOrNull(entryJsonFile.readText())
            ?: run {
                toast("entry.json 文件为空或已损坏")
                return false
            }
        val videoDir = MiaoDocumentFile(this, entryDirFile, "/${entry.videoDirName}")

        if (!videoDir.exists() || !videoDir.isDirectory) {
            val videoFile = entryDirFile.listFiles().find {
                it.isFile && it.name?.startsWith(entry.videoDirName) == true
                        && it.name?.endsWith(".mp4") == true
            }
            if (videoFile == null) {
                toast("找不到视频文件夹：${entry.videoDirName}")
                return false
            }
            // 直接复制mp4文件
            appState.putTaskStatus(
                TaskStatus.Copying(
                    name = entry.name,
                    entryDirPath = entryDirPath,
                    cover = entry.cover,
                    progress = 0f,
                )
            )
            launchExport(outFile) {
                copyFile(MiaoDocumentFile(this@BiliDownService, videoFile), outFile)
            }
            return true
        }
//        val videoIndexJsonFile = File(videoDirPath, "index.json")
//        if (!videoIndexJsonFile.exists()) {
//            toast("缓存文件丢失，请重新缓存")
//            return false
//        }
//        val videoIndexJson = videoIndexJsonFile.readText()
        if (entry.media_type == 1) {
            // 多段blv(flv)视频
            val blvFiles = mutableListOf<MiaoDocumentFile>()
            var blvIndex = 0
            while (true) {
                val file = MiaoDocumentFile(this, videoDir.documentFile, "/${blvIndex}.blv")
                if (file.exists()) {
                    blvFiles.add(file)
                    blvIndex++
                } else {
                    break
                }
            }
            if (blvFiles.isEmpty()) {
                toast("找不到视频文件：0.blv")
                return false
            }
            appState.putTaskStatus(
                TaskStatus.CopyingToTemp(
                    name = entry.name,
                    entryDirPath = entryDirPath,
                    cover = entry.cover,
                    progress = 0f,
                )
            )
            launchExport(outFile) {
                val tempFiles = blvFiles.map {
                    val tempF = File(getTempPath(), it.name)
                    it.copyToTemp(tempF)
                    tempF
                }
                appState.putTaskStatus(
                    TaskStatus.InProgress(
                        name = entry.name,
                        entryDirPath = entryDirPath,
                        cover = entry.cover,
                        progress = 0f
                    )
                )
                mergerVideos(
                    tempFiles,
                    outFile
                )
            }
            return true
        } else {
            // 音视频分离视频
            val videoFile = MiaoDocumentFile(this, videoDir.documentFile, "/video.m4s")
            val audioFile = MiaoDocumentFile(this, videoDir.documentFile, "/audio.m4s")
            if (!videoFile.exists()) {
                toast("找不到视频文件：video.m4s")
                return false
            }
            if (!audioFile.exists()) {
                // 直接复制
                appState.putTaskStatus(
                    TaskStatus.Copying(
                        name = entry.name,
                        entryDirPath = entryDirPath,
                        cover = entry.cover,
                        progress = 0f,
                    )
                )
                launchExport(outFile) {
                    copyFile(videoFile, outFile)
                }
                return true
            }
            appState.putTaskStatus(
                TaskStatus.CopyingToTemp(
                    name = entry.name,
                    entryDirPath = entryDirPath,
                    cover = entry.cover,
                    progress = 0f,
    //                audioFile = audioFile,
    //                videoFile = videoFile,
                )
            )
            launchExport(outFile) {
                val tempVideoFile = File(getTempPath(), "video.m4s")
                val tempAudioFile = File(getTempPath(), "audio.m4s")
                videoFile.copyToTemp(tempVideoFile)
                audioFile.copyToTemp(tempAudioFile)
                appState.putTaskStatus(
                    TaskStatus.InProgress(
                        name = entry.name,
                        entryDirPath = entryDirPath,
                        cover = entry.cover,
                        progress = 0f
                    )
                )
                mergerVideoAndAudio(
                    tempVideoFile,
                    tempAudioFile,
                    outFile
                )
            }
            return true
        }
    }

    private fun launchExport(
        outFile: File,
        block: suspend () -> Unit,
    ) {
        exportJob = exportScope.launch {
            try {
                block()
                val currentStatus = appState.taskStatus.value
                putOutRecord(
                    currentStatus.entryDirPath,
                    outFile.path,
                    outFile.name,
                    currentStatus.cover,
                    status = OutRecord.STATUS_SUCCESS
                )
                deleteTempFiles()
                appState.putTaskStatus(TaskStatus.InIdle)
            } catch (e: CancellationException) {
                discardOutput(outFile)
                appState.putTaskStatus(TaskStatus.InIdle)
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                discardOutput(outFile)
                appState.putTaskStatus(
                    TaskStatus.Error(
                        appState.taskStatus.value,
                        e.message ?: e.toString(),
                    )
                )
            }
        }
    }

    private fun discardOutput(outFile: File) {
        outFile.delete()
        deleteTempFiles()
    }

    private fun deleteTempFiles() {
        File(getTempPath()).deleteRecursively()
    }

    private fun updateProgress(progress: Int, progressTime: Long) {
        val taskStatus = appState.taskStatus.value
        if (taskStatus is TaskStatus.InProgress) {
            appState.putTaskStatus(
                taskStatus.copy(progress = progress.toFloat() / 100f)
            )
        }
    }

    /**
     * 上次导出途中应用被结束时，记录会停留在进行中，移除后才能重新添加
     */
    private suspend fun removeInterruptedRecords() {
        val outRecordDao = appDatabase.outRecordDao()
        outRecordDao.getAllByStatus(OutRecord.STATUS_IN_PROGRESS).forEach {
            outRecordDao.delete(it)
        }
    }

    /**
     * 取消正在进行的任务，或移除出错的任务，之后会自动开始队列中的下一个任务
     */
    suspend fun cancelTask() {
        val status = appState.taskStatus.value
        if (status is TaskStatus.InIdle) {
            return
        }
        val outRecordDao = appDatabase.outRecordDao()
        outRecordDao.findByPath(status.entryDirPath)
            ?.takeIf { it.status != OutRecord.STATUS_SUCCESS }
            ?.let { outRecordDao.delete(it) }
        if (status is TaskStatus.Error) {
            appState.putTaskStatus(TaskStatus.InIdle)
            return
        }
        isCancelRequested = true
        if (remoteOutFile != null) {
            val isKilled = withContext(Dispatchers.IO) { RemoteServiceUtil.killUserService() }
            if (!isKilled) {
                appState.putTaskStatus(TaskStatus.InIdle)
            }
        } else {
            exportJob?.cancel()
            FFmpegRunner.cancel()
        }
    }

    private suspend fun copyFile(
        inputFile: File,
        outFile: File
    ) {
        FileInputStream(inputFile).use { input ->
            FileOutputStream(outFile).use { output ->
                input.copyToCancellable(output)
            }
        }
    }

    private suspend fun copyFile(
        inputFile: MiaoDocumentFile,
        outFile: File
    ) {
        inputFile.copyToTemp(outFile)
    }

    private suspend fun mergerVideoAndAudio(
        videoFile: File,
        audioFile: File,
        outFile: File,
    ) {
        if (!outFile.parentFile!!.exists()) {
            outFile.parentFile!!.mkdir()
        }
        if (Av1Muxer.isAv1(videoFile)) {
            Av1Muxer.merge(videoFile, audioFile, outFile, ::updateProgress)
            return
        }
        val commands = RxFFmpegCommandList().apply {
            append("-i")
            append(videoFile.absolutePath)
            append("-i")
            append(audioFile.absolutePath)
            append("-c")
            append("copy")
            append("-strict")
            append("experimental")
            append(outFile.absolutePath)
        }.build()
        //开始执行FFmpeg命令
        currentCoroutineContext().ensureActive()
        FFmpegRunner.run(commands, ::updateProgress)
    }

    private suspend fun mergerVideos(
        videoFiles: List<File>,
        outFile: File,
    ) {
        if (!outFile.parentFile!!.exists()) {
            outFile.parentFile!!.mkdir()
        }
        val ffTxtFile = File(getTempPath(), ".ff.txt")
        if (ffTxtFile.exists() && ffTxtFile.isDirectory) {
            ffTxtFile.deleteRecursively()
            ffTxtFile.delete()
        }
        val ffTxtContent = videoFiles.map {
                file -> "file ${CommandUtil.filePath(file)}"
        }.joinToString("\n")
        ffTxtFile.writeText(ffTxtContent)
        val commands = RxFFmpegCommandList().apply {
            append("-f")
            append("concat")
            append("-safe")
            append("0")
            append("-i")
            append(ffTxtFile.absolutePath)
            append("-c")
            append("copy")
            append(outFile.absolutePath)
        }.build()
        //开始执行FFmpeg命令
        currentCoroutineContext().ensureActive()
        FFmpegRunner.run(commands, ::updateProgress)
    }

    private suspend fun putOutRecord(
        entryDirPath: String,
        outFilePath: String,
        title: String,
        cover: String,
        status: Int,
        message: String? = null,
    ) {
        val outRecordDao = appDatabase.outRecordDao()
        val record = outRecordDao.findByPath(entryDirPath)
        val currentTime = System.currentTimeMillis()
        if (record == null) {
            val newRecord = OutRecord(
                entryDirPath = entryDirPath,
                outFilePath = outFilePath,
                title = title,
                cover = cover,
                status = status,
                type = 1,
                createTime = currentTime,
                updateTime = currentTime,
                message = message,
            )
            outRecordDao.insertAll(newRecord)
        } else {
            val newRecord = record.copy(
                entryDirPath = entryDirPath,
                outFilePath = outFilePath,
                title = title,
                cover = cover,
                status = status,
                message = message,
                updateTime = currentTime,
            )
            outRecordDao.update(newRecord)
        }
    }

    fun tryAddOutRecord(
        entryDirPath: String,
        outFilePath: String,
        title: String,
        cover: String,
    ) {
        exportScope.launch {
            putOutRecord(
                entryDirPath, outFilePath, title, cover,
                status = OutRecord.STATUS_SUCCESS
            )
        }
    }

    suspend fun getRecordList(): List<OutRecord> {
        return appDatabase.outRecordDao().getAll()
    }

    suspend fun getRecordList(status: Int): List<OutRecord> {
        return appDatabase.outRecordDao().getAllByStatus(status)
    }

    suspend fun getRecordList(paths: Array<String>): List<OutRecord> {
        return appDatabase.outRecordDao().getAllByEntryDirPaths(paths)
    }

    suspend fun startTask(
        task: OutRecord,
    ) {
        // 先标记再开始，避免覆盖任务很快结束后写入的状态
        val outRecordDao = appDatabase.outRecordDao()
        outRecordDao.update(task.copy(status = OutRecord.STATUS_IN_PROGRESS))
        val isSuccess = exportBiliVideo(
            task.entryDirPath,
            File(task.outFilePath)
        )
        if (!isSuccess) {
            outRecordDao.update(task)
        }
    }

    suspend fun addTask(
        entryDirPath: String,
        outFilePath: String,
        title: String,
        cover: String,
    ) {
        val outRecordDao = appDatabase.outRecordDao()
        val record = outRecordDao.findByPath(entryDirPath)
        val currentTime = System.currentTimeMillis()
        if (record == null) {
            val newRecord = OutRecord(
                entryDirPath = entryDirPath,
                outFilePath = outFilePath,
                title = title,
                cover = cover,
                status = OutRecord.STATUS_WAIT,
                type = 1,
                createTime = currentTime,
                updateTime = currentTime,
            )
            outRecordDao.insertAll(newRecord)
            toast("成功创建任务：${title}")
        } else {
            if (record.status == OutRecord.STATUS_SUCCESS) {
                toast("该视频已导出：${record.title}")
            } else {
                toast("该视频已在队列中：${record.title}")
            }
        }
    }

    suspend fun delTask(
        task: OutRecord,
        isDeleteFile: Boolean,
    ) {
        if (isDeleteFile) {
            val outFile = File(task.outFilePath)
            if (outFile.exists()) {
                outFile.delete()
            }
            appDatabase.outRecordDao().delete(task)
            withContext(Dispatchers.Main) {
                toast("已删除记录及文件${task.title}")
            }
        } else {
            appDatabase.outRecordDao().delete(task)
            withContext(Dispatchers.Main) {
                toast("已删除记录${task.title}")
            }
        }
    }

    private suspend fun toast(message: String) {
        val duration = if (message.length > 10) {
            Toast.LENGTH_LONG
        } else {
            Toast.LENGTH_SHORT
        }
        withContext(Dispatchers.Main) {
            Toast.makeText(this@BiliDownService, message, duration)
                .show()
        }
    }

    private fun getTempPath(): String {
        var file = File(getExternalFilesDir(null), "../temp")
        if (!file.exists()) {
            file.mkdir()
        }
        return file.canonicalPath
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }

}