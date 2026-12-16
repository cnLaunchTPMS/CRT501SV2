package com.cnlaunch.et3550blehelper.ble.data

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonSyntaxException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

// BLE 库共享同一个读取回调。控制指令和本轮所有分包必须串行完成。
internal object JsonPacketReader {
  private val mutex = Mutex()
  private val gson = Gson()
  private const val CALLBACK_TIMEOUT_MS = 5_000L

  suspend fun read(
    interval: Long,
    start: ((Boolean) -> Unit) -> Unit,
    readPacket: ((Boolean, ByteArray) -> Unit) -> Unit,
    onRetry: (String) -> Unit
  ): String = mutex.withLock {
    // 分包冲突或无进展时仅重发一次 RDC，绝不混用两轮数据。
    for (attempt in 0..1) {
      val written = CompletableDeferred<Boolean>()
      start { written.complete(it) }
      if (withTimeoutOrNull(CALLBACK_TIMEOUT_MS) { written.await() } != true) {
        throw IOException("Read control write failed or timed out")
      }
      delay(1000)

      var result: String? = null
      var packetError: String? = null
      val assembler = JsonPacketAssembler(object : JsonPacketAssembler.AssemblerCallback {
        override fun onComplete(json: String) { result = json }
        override fun onError(error: String) { packetError = error }
      })

      for (index in 1..300) {
        val started = System.nanoTime()
        val packet = CompletableDeferred<ByteArray>()
        readPacket { ok, data -> packet.complete(if (ok) data else byteArrayOf()) }
        val data = withTimeoutOrNull(CALLBACK_TIMEOUT_MS) { packet.await() }
          ?: throw IOException("Read callback timeout")
        if (data.isEmpty()) throw IOException("Read failed")
        assembler.accept(data)
        if (packetError != null) break
        val json = result
        if (json != null) {
          // 长读取即使包号齐全，拼接处仍可能混入其他包的数据。
          if ((data[1].toInt() and 0xFF) > 1) {
            try {
              // 宿主可能使用 Gson 2.8.5，使用新旧版本都支持的实例方法。
              gson.fromJson(json, JsonElement::class.java)
            } catch (e: JsonSyntaxException) {
              packetError = "Malformed multi-packet JSON"
              break
            }
          }
          return@withLock json
        }
        // 保留调用方指定的两次读取起始时间间隔，慢回调不会导致请求重叠。
        val elapsed = (System.nanoTime() - started) / 1_000_000
        if (interval > elapsed) delay(interval - elapsed)
      }
      val reason = packetError ?: throw IOException("Read packet limit exceeded")
      if (attempt == 1) throw IOException(reason)
      onRetry(reason)
    }
    throw IOException("Read failed")
  }
}
