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
    private var frameSeq = 1

    // 握手包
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

            socket.getOutputStream().write(HANDSHAKE_PACKET)
            socket.getOutputStream().flush()

            if (!negotiated.await(8, TimeUnit.SECONDS)) {
                throw IOException("小牛仪表未响应握手")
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
                    // 寻找包头 5a a5
                    while (i <= offset - 5) {
                        if (buffer[i] == 0x5a.toByte() && buffer[i+1] == 0xa5.toByte()) {
                            val len = ((buffer[i+2].toInt() and 0xFF) shl 8) or (buffer[i+3].toInt() and 0xFF)
                            val cmd = buffer[i+4]
                            
                            if (cmd == 0x06.toByte()) {
                                // 收到应答包，握手完成
                                negotiated.countDown()
                            }
                            
                            // 既然找到了包，就把这些数据从 buffer 里剔除
                            if (i + len + 4 <= offset) {
                                System.arraycopy(buffer, i + len + 4, buffer, i, offset - (i + len + 4))
                                offset -= (len + 4)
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
            
            // 小牛可能要求单帧的数据不能太大，超过 60KB 的 I 帧可能需要做分片
            val MAX_DATA_SIZE = 1400 
            var offset = 0
            
            while (offset < annexB.size) {
                val chunkSize = Math.min(MAX_DATA_SIZE, annexB.size - offset)
                val packetDataLen = chunkSize + 6
                
                val header = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                header.put(0x5a.toByte()).put(0xa5.toByte())
                header.putShort(packetDataLen.toShort())
                header.put(0x03.toByte()).put(0x05.toByte())
                
                // 尝试用小牛的序列号格式，而不是时间戳
                header.putInt(frameSeq)

                val packet = ByteArray(8 + chunkSize + 1)
                System.arraycopy(header.array(), 0, packet, 0, 8)
                System.arraycopy(annexB, offset, packet, 8, chunkSize)
                packet[packet.size - 1] = 0x96.toByte() // 包尾

                socket.getOutputStream().write(packet)
                offset += chunkSize
            }
            socket.getOutputStream().flush()
            frameSeq++
            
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
