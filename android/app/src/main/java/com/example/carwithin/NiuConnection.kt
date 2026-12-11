package com.example.carwithin

import android.util.Log
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class NiuConnection : AutoCloseable {
    private val socket = Socket()
    private val negotiated = CountDownLatch(1)
    @Volatile private var closed = false
    @Volatile private var failure: IOException? = null
    private var configSent = false
    private var handshakeStep = 0

    private val PROBE_PACKET = byteArrayOf(
        0x5a.toByte(), 0xa5.toByte(), 0x00, 0x0a, 0x05, 0x09, 0x00, 0x00, 0x00, 0x00, 0x01, 0x1c, 0xd3.toByte(), 0x96.toByte()
    )
    private val HANDSHAKE_PACKET = byteArrayOf(
        0x5a.toByte(), 0xa5.toByte(), 0x00, 0x06, 0x05, 0x07, 0x00, 0x34, 0x68, 0x96.toByte()
    )

    fun start(route: P2pController.Route) {
        try {
            if (route.network() != null) route.network().bindSocket(socket)
            val remoteIp = route.remote ?: java.net.InetAddress.getByName("192.168.1.1")
            socket.bind(InetSocketAddress(route.local, 0))
            socket.connect(InetSocketAddress(remoteIp, 11119), 4000)
            socket.tcpNoDelay = true
            receive()

            socket.getOutputStream().write(PROBE_PACKET)
            socket.getOutputStream().flush()
            Thread.sleep(180)

            socket.getOutputStream().write(HANDSHAKE_PACKET)
            socket.getOutputStream().flush()
            handshakeStep = 1

            if (!negotiated.await(8, TimeUnit.SECONDS)) {
                throw IOException("小牛仪表未响应完全握手")
            }
        } catch (e: Exception) {
            fail(e)
            throw e
        }
    }

    private fun receive() {
        Thread {
            try {
                val input = DataInputStream(socket.getInputStream())
                val buffer = ByteArray(8192)
                var offset = 0
                while (!closed) {
                    val size = input.read(buffer, offset, buffer.size - offset)
                    if (size < 0) break
                    offset += size

                    var i = 0
                    while (i <= offset - 6) {
                        if (buffer[i] == 0x5a.toByte() && buffer[i+1] == 0xa5.toByte()) {
                            val len = ((buffer[i+2].toInt() and 0xFF) shl 8) or (buffer[i+3].toInt() and 0xFF)
                            val totalLen = 4 + len

                            if (i + totalLen <= offset) {
                                val cmd = buffer[i+4]
                                val subCmd = buffer[i+5]

                                if (cmd == 0x06.toByte()) {
                                    if (subCmd == 0x07.toByte() && handshakeStep == 1) {
                                        handshakeStep = 2
                                        Thread {
                                            try {
                                                Thread.sleep(220)
                                                socket.getOutputStream().write(HANDSHAKE_PACKET)
                                                socket.getOutputStream().flush()
                                                negotiated.countDown()
                                            } catch (_: Exception) {}
                                        }.start()
                                    }
                                }
                                System.arraycopy(buffer, i + totalLen, buffer, i, offset - (i + totalLen))
                                offset -= totalLen
                                continue
                            }
                        }
                        i++
                    }
                    // 修复：不直接置0，保留半包数据
                    if (offset >= buffer.size - 100) {
                        val tmp = ByteArray(offset)
                        System.arraycopy(buffer,0,tmp,0,offset)
                        System.arraycopy(tmp,0,buffer,0,offset)
                    }
                }
            } catch (e: Exception) {
                fail(e)
            }
        }.apply { name = "Niu Receive"; isDaemon = true }.start()
    }

    fun send(annexB: ByteArray, timestampMs: Long) {
    fun send(annexB: ByteArray, timestampMs: Long) {
    try {
        checkHealth()
        if (annexB.isEmpty()) {
            Log.d("NiuConnection","send: annexB empty, skip")
            return
        }
        Log.d("NiuConnection","send frame annexB.size=${annexB.size}")

        // 1. 开头带 SPS/PPS 时，先单独发一个 config 帧（只发一次）
        var frameStart = 0
        if (Avc.hasNal(annexB, 7)) {
            frameStart = skipParamSets(annexB)
            if (frameStart > 0 && !configSent) {
                sendFrame(annexB, 0, frameStart, 0, 0, frameStart)
                configSent = true
            }
        }

        // 2. 剩余帧数据（IDR/P 切片，保留起始码）按 4096 字节分片
        val frameLen = annexB.size - frameStart
        if (frameLen <= 0) return
        val maxPayload = 4096
        val totalChunks = (frameLen + maxPayload - 1) / maxPayload
        var cursor = frameStart
        var chunkIdx = 0
        while (cursor < annexB.size) {
            val chunkSize = minOf(maxPayload, annexB.size - cursor)
            val remaining = totalChunks - 1 - chunkIdx
            sendFrame(annexB, cursor, chunkSize, chunkIdx, remaining, frameLen)
            cursor += chunkSize
            chunkIdx++
        }
        socket.getOutputStream().flush()
    } catch (e: Exception) {
        Log.e("NiuConnection","send exception", e)
        fail(e)
    }
    private fun skipParamSets(annexB: ByteArray): Int {
    var cursor = 0
    var sawSps = false
    while (cursor < annexB.size) {
        val prefix = Avc.startLength(annexB, cursor)
        if (prefix == 0) { cursor++; continue }
        val nalType = annexB[cursor + prefix].toInt() and 0x1F
        if (nalType == 7) { sawSps = true; cursor = nextNal(annexB, cursor + prefix); continue }
        if (nalType == 8 && sawSps) { cursor = nextNal(annexB, cursor + prefix); continue }
        break
    }
    return cursor
}

private fun nextNal(annexB: ByteArray, from: Int): Int {
    var i = from
    while (i < annexB.size && Avc.startLength(annexB, i) == 0) i++
    return i
}

private fun sendFrame(data: ByteArray, offset: Int, len: Int, chunkIdx: Int, remaining: Int, totalSize: Int) {
    val totalLenField = 14 + len
    val header = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN)
    header.put(0x5a.toByte()).put(0xa5.toByte())
    header.putShort(totalLenField.toShort())
    header.put(0x03.toByte()).put(0x05.toByte())
    header.put((chunkIdx and 0xFF).toByte()).put(0x6b.toByte())
    header.put(0x1b.toByte()).put(0xb8.toByte()).put(0xc0.toByte()).put(0x00.toByte())  // 会话ID（抓包常量）
    header.put(((totalSize shr 16) and 0xFF).toByte())
    header.put(((totalSize shr 8) and 0xFF).toByte())
    header.put((totalSize and 0xFF).toByte())
    header.put(0x00.toByte())
    header.put((remaining and 0xFF).toByte())

    val packet = ByteArray(17 + len + 1)
    System.arraycopy(header.array(), 0, packet, 0, 17)
    System.arraycopy(data, offset, packet, 17, len)
    packet[packet.size - 1] = 0x96.toByte()
    socket.getOutputStream().write(packet)
}}

    private fun sendPacket(data: ByteArray, dataOffset: Int, dataLength: Int, seq: Short, ts: Long, headerLen4: Int) {
        // SPS/PPS包长度：cmd+sub+seq+ts+headerLen4 =12 + payload +尾字节
        val totalLenField = 12 + dataLength + 1
        val header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        header.put(0x5a.toByte()).put(0xa5.toByte())
        header.putShort(totalLenField.toShort())
        header.put(0x03.toByte()).put(0x05.toByte())
        header.putShort(seq)
        header.putInt((ts and 0xFFFFFFFFL).toInt())
        header.putInt(headerLen4)

        val packet = ByteArray(16 + dataLength + 1)
        System.arraycopy(header.array(), 0, packet, 0, 16)
        System.arraycopy(data, dataOffset, packet, 16, dataLength)
        packet[packet.size - 1] = 0x96.toByte()
        socket.getOutputStream().write(packet)
    }

    private fun checkHealth() {
        failure?.let { throw it }
        if (closed) throw IOException("小牛会话已停止")
    }

    private fun fail(e: Exception) {
        if (!closed) {
            failure = if (e is IOException) e else IOException(e.message, e)
            close()
        }
    }

    override fun close() {
        closed = true
        negotiated.countDown()
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}
