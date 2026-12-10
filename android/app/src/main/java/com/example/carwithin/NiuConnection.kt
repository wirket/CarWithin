package com.example.carwithin

import android.os.SystemClock
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// 专门适配小牛 NX 风速 Pro 的投屏连接类
internal class NiuConnection : AutoCloseable {
    private val socket = Socket()
    private val negotiated = CountDownLatch(1)
    @Volatile private var closed = false
    @Volatile private var failure: IOException? = null
    private var nextKeepalive = 0L
    private var frameSequence = 0

    // 固定的握手包
    private val HANDSHAKE_PACKET = byteArrayOf(
        0x5a.toByte(), 0xa5.toByte(), 0x00, 0x06, 0x05, 0x07, 0x00, 0x34, 0x68, 0x96.toByte()
    )

    fun start(route: P2pController.Route) {
        try {
            // 1. 连接仪表 (小牛的 IP 一般是 192.168.1.1，端口 11119)
            if (route.network() != null) route.network().bindSocket(socket)
            val remoteIp = route.remote ?: "192.168.1.1" 
            socket.bind(InetSocketAddress(route.local, 0))
            socket.connect(InetSocketAddress(remoteIp, 11119), 4000)
            socket.tcpNoDelay = true

            // 2. 启动接收线程，等待仪表回复握手包
            receive()

            // 3. 发送握手包
            socket.getOutputStream().write(HANDSHAKE_PACKET)
            socket.getOutputStream().flush()

            // 4. 等待仪表返回成功的握手包
            if (!negotiated.await(5, TimeUnit.SECONDS)) {
                throw IOException("小牛仪表未响应握手")
            }
            checkHealth()
        } catch (e: Exception) {
            fail(e)
            throw e
        }
    }

    private fun receive() {
        Thread {
            try {
                val input = DataInputStream(socket.getInputStream())
                val buffer = ByteArray(4096)
                while (!closed) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    
                    // 简单判断：如果收到 5a a5 开头的包，且包含 06 07，说明握手成功
                    if (size >= 11 && buffer[0] == 0x5a.toByte() && buffer[1] == 0xa5.toByte()) {
                        if (buffer[4] == 0x06.toByte()) {
                            negotiated.countDown() // 握手成功，放行
                        }
                    }
                }
            } catch (e: Exception) {
                fail(e)
            }
        }.apply { name = "Niu Receive"; isDaemon = true }.start()
    }

    // 核心方法：发送一帧 H.264 视频画面
    fun send(annexB: ByteArray, timestampMs: Long) {
        try {
            checkHealth()
            
            val MAX_DATA_SIZE = 1400 
            var offset = 0
            frameSequence++
            
            while (offset < annexB.length) {
                val chunkSize = Math.min(MAX_DATA_SIZE, annexB.length - offset)
                val packetDataLen = chunkSize + 6
                
                val header = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                header.put(0x5a.toByte()).put(0xa5.toByte())
                header.putShort(packetDataLen.toShort())
                header.put(0x03.toByte()).put(0x05.toByte())
                header.putInt((timestampMs and 0xFFFFFFFFL).toInt())

                val packet = ByteArray(8 + chunkSize + 1)
                System.arraycopy(header.array(), 0, packet, 0, 8)
                System.arraycopy(annexB, offset, packet, 8, chunkSize)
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
