package com.cnlaunch.et3550blehelper.ble.data

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class JsonPacketReaderTest {
  private val json = "{\"PSLS\":[\"${"a".repeat(480)}\"]}"
  private val packets = JsonPacketAssembler.generatePackets(json, 240)

  @Test fun conflictingTailRestartsWithCleanState() = runBlocking {
    val corrupt = packets[0].copyOf()
    "UICK ".toByteArray().copyInto(corrupt, 239)
    var starts = 0
    var reads = 0
    var reason = ""
    val result = JsonPacketReader.read(0,
      start = { starts++; it(true) },
      readPacket = { done ->
        val packet = if (starts == 1) {
          if (reads == 0) packets[0] else corrupt
        } else {
          packets[reads - 2]
        }
        reads++
        done(true, packet)
      },
      onRetry = { reason = it }
    )
    assertEquals(json, result)
    assertTrue(reason.contains("Conflicting packet seq=0"))
    assertEquals(2, starts)
    assertEquals(5, reads)
  }

  @Test fun missingPacketAndStuckLastPacketFailAfterOneRetry() = runBlocking {
    var starts = 0
    var reads = 0
    val failure = runCatching {
      JsonPacketReader.read(0,
        start = { starts++; it(true) },
        readPacket = { it(true, if (reads++ == 0) packets.first() else packets.last()) },
        onRetry = { assertTrue(it.contains("missing=[1]")) }
      )
    }.exceptionOrNull()
    assertTrue(failure is IOException)
    assertTrue(failure!!.message!!.contains("missing=[0, 1]"))
    assertEquals(2, starts)
    assertEquals(7, reads)
  }

  @Test fun invalidJsonIsRejectedEvenWhenAllSequencesArrive() = runBlocking {
    val bad = packets.last().copyOf().also { it[it.lastIndex] = ']'.code.toByte() }
    val stream = packets.dropLast(1) + listOf(bad) + packets
    var index = 0
    val result = JsonPacketReader.read(0,
      start = { it(true) },
      readPacket = { it(true, stream[index++]) },
      onRetry = { assertTrue(it.contains("Malformed")) }
    )
    assertEquals(json, result)
    assertEquals(stream.size, index)
  }

  @Test fun slowCallbackAndOneDuplicateStillCompleteInOrder() = runBlocking {
    val stream = listOf(packets[0], packets[0], packets[2], packets[1])
    var pending = false
    var reads = 0
    val result = JsonPacketReader.read(1,
      start = { it(true) },
      readPacket = { done ->
        check(!pending)
        pending = true
        launch {
          delay(10)
          pending = false
          done(true, stream[reads++])
        }
      },
      onRetry = { error(it) }
    )
    assertEquals(4, reads)
    assertEquals(json, result)
  }
}
