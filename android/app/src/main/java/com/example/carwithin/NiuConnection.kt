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

            // 先启动接收线程
            receive()

            // 发送握手包
            socket.getOutputStream().write(HANDSHAKE_PACKET)
            socket.getOutputStream().flush()

            // 把等待时间延长到 8 秒，防止仪表响应慢
            if (!negotiated.await(8, TimeUnit.SECONDS)) {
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
                var offset = 0
                
                while (!closed) {
                    // 把读到的数据追加到缓冲区的后面
                    val size = input.read(buffer, offset, buffer.size - offset)
                    if (size < 0) break
                    offset += size
                    
                    // 在已经收到的所有数据里寻找 5a a5 开头，并且第 5 个字节是 06 的包
                    var i = 0
                    while (i <= offset - 5) {
                        if (buffer[i] == 0x5a.toByte() && buffer[i+1] == 0xa5.toByte() && buffer[i+4] == 0x06.toByte()) {
                            negotiated.countDown() // 找到握手回应，放行
                            break
                        }
                        i++
                    }
                    
                    // 缓冲区满了就重置，防止越界
                    if (offset >= buffer.size - 11) {
                        offset = 0
                    }
                }
            } catch (e: Exception) {
                fail(e)
            }
        }.apply { name = "Niu Receive"; isDaemon = true }.start()
    }

    fun send(annexB: ByteArray, timestampMs: Long) {
        try {
            checkHealth()
            val MAX_DATA_SIZE = 1400 
            var offset = 0
            
            while (offset < annexB.size) {
                val chunkSize = Math.min(MAX_DATA_SIZE, annexB.size - offset)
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
