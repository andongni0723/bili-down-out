package cn.a10miaomiao.bilidown.common

import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.coroutineContext

suspend fun InputStream.copyToCancellable(output: OutputStream) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        coroutineContext.ensureActive()
        val byteRead = read(buffer)
        if (byteRead == -1) break
        output.write(buffer, 0, byteRead)
    }
}
