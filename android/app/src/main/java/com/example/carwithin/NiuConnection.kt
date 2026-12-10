package com.example.carwithin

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
    private var frameSeq = 0
    private var handshakeStep = 0 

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

            // 第一次握手
            sendHandshake()
            handshakeStep = 1

            // 等待最多 2 秒接收仪表的 06 09 许可，如果没有也强行放行
            negotiated.await(2, TimeUnit.SECONDS)
        } catch (e: Exception) {
            fail(e)
            throw e
        }
    }

    private fun sendHandshake() {
        socket.getOutputStream().write(HANDSHAKE_PACKET)
        socket.getOutputStream().flush()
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
                    while (i <= offset - 5) {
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
                                                Thread.sleep(200)
                                                sendHandshake()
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
                    if (offset >= buffer.size - 100) offset = 0
                }
            } catch (e: Exception) {
                fail(e)
            }
        }.apply { name = "Niu Receive"; isDaemon = true }.start()
    }

    fun send(annexB: ByteArray, timestampMs: Long) {
        try {
            checkHealth()
            
            // 抓包发现每包最大数据量为 4095（加上16字节头和1字节尾巴正好 4112）
            val MAX_DATA_SIZE = 4095 
            var offset = 0
            val currentSeq = (frameSeq++).toShort()
            val totalFrameSize = annexB.size

            while (offset < annexB.size) {
                val chunkSize = Math.min(MAX_DATA_SIZE, annexB.size - offset)
                
                // 长度 = 16(头) + chunkSize(数据) + 1(尾 0x96)
                val totalLenField = 16 + chunkSize + 1

                val header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                header.put(0x5a.toByte()).put(0xa5.toByte()) // 魔数 5a a5
                header.putShort(totalLenField.toShort())     // 包长度
                header.put(0x03.toByte()).put(0x05.toByte()) // 视频指令
                header.putShort(currentSeq)                  // 帧序号
                header.putInt((timestampMs and 0xFFFFFFFFL).toInt()) // 时间戳
                header.putInt(totalFrameSize)                // 整帧大小

                val packet = ByteArray(16 + chunkSize + 1)
                System.arraycopy(header.array(), 0, packet, 0, 16)
                System.arraycopy(annexB, offset, packet, 16, chunkSize)
                packet[packet.size - 1] = 0x96.toByte() // 包尾

                socket.getOutputStream().write(packet)
                offset += chunkSize
            }
            socket.getOutputStream().flush()
            
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun checkHealth() {
        failure?.let { throw it }
        if (closed) throw IOException("小牛会话已停止")
    }

    private fun fail(e: Exception) {
        if (!closed) {
            failure = if (e is IOException) e else IOException("小牛连接异常: ${e.message}", e)
            close()
        }
    }

    override fun close() {
        closed = true
        negotiated.countDown()
        try { socket.close() } catch (_: Exception) {}
    }
}
