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
            
            // ① 按 AI 的指示，把握手间隔改成了 350 毫秒
            Thread.sleep(350)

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

    // ② 这是全新的 send 方法，直接暴力切片
    fun send(annexB: ByteArray, timestampMs: Long, spsLevel: Int) {
        try {
            checkHealth()
            if (annexB.isEmpty()) {
                Log.d("NiuConnection","send: annexB empty, skip")
                return
            }
            Log.d("NiuConnection","send annexB.size=${annexB.size}")

            // 1. 修补 SPS level_idc 为 22（2.2级别）
            val data = patchSpsLevel(annexB, spsLevel)

            // 2. 整个数据按 4096 字节分片
            val maximumFragment = 4096
            val count = (data.size + maximumFragment - 1) / maximumFragment
            for (index in 0 until count) {
                val start = index * maximumFragment
                val end = minOf(start + maximumFragment, data.size)
                val chunkSize = end - start

                // 头 17 字节：5a a5 [len] 03 05 [6个0] [整帧大小3B] [倒计数2B]
                val len = 16 + chunkSize
                val header = ByteBuffer.allocate(17).order(ByteOrder.BIG_ENDIAN)
                header.put(0x5a.toByte()).put(0xa5.toByte())
                header.putShort(len.toShort())
                header.put(0x03.toByte()).put(0x05.toByte())
                header.put(0x00.toByte()).put(0x00.toByte()).put(0x00.toByte())
                header.put(0x00.toByte()).put(0x00.toByte()).put(0x00.toByte())
                header.put(((data.size shr 16) and 0xFF).toByte())
                header.put(((data.size shr 8) and 0xFF).toByte())
                header.put((data.size and 0xFF).toByte())
                header.putShort((count - 1 - index).toShort())

                // 数据 + 尾 3 字节：00 00 96
                val packet = ByteArray(17 + chunkSize + 3)
                System.arraycopy(header.array(), 0, packet, 0, 17)
                System.arraycopy(data, start, packet, 17, chunkSize)
                packet[17 + chunkSize] = 0x00
                packet[17 + chunkSize + 1] = 0x00
                packet[17 + chunkSize + 2] = 0x96.toByte()
                socket.getOutputStream().write(packet)
            }
            socket.getOutputStream().flush()
        } catch (e: Exception) {
            Log.e("NiuConnection","send exception", e)
            fail(e)
        }
    }

    // ③ 强制把 SPS 里的等级改成 22
    private fun patchSpsLevel(annexB: ByteArray, level: Int): ByteArray {
        var i = 0
        while (i < annexB.size - 4) {
            val prefix = Avc.startLength(annexB, i)
            if (prefix == 0) { i++; continue }
            val nalStart = i + prefix
            val nalType = annexB[nalStart].toInt() and 0x1F
            if (nalType == 7 && nalStart + 3 < annexB.size && annexB[nalStart + 3].toInt() != level) {
                val copy = annexB.clone()
                copy[nalStart + 3] = level.toByte()
                return copy
            }
            i = nalStart + 1
        }
        return annexB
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
        try { socket.close() } catch (_: Exception) {}
    }
}
