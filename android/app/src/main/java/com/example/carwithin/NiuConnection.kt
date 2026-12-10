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

            sendHandshake()
            handshakeStep = 1

            // 等待仪表的 06 09 准备就绪指令
            if (!negotiated.await(8, TimeUnit.SECONDS)) {
                throw IOException("小牛仪表未响应完全握手")
            }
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
                                                Thread.sleep(200)
                                                sendHandshake()
                                            } catch (_: Exception) {}
                                        }.start()
                                    } else if (subCmd == 0x09.toByte() && handshakeStep == 2) {
                                        handshakeStep = 3
                                        negotiated.countDown()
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
            if (annexB.isEmpty()) return
            
            var cursor = 0
            val currentSeq = (frameSeq++).toShort()

            while (cursor < annexB.size) {
                val prefix = Avc.startLength(annexB, cursor)
                if (prefix == 0) {
                    cursor++ 
                    continue
                }

                val nalStart = cursor + prefix
                var nalEnd = nalStart
                while (nalEnd < annexB.size && Avc.startLength(annexB, nalEnd) == 0) {
                    nalEnd++
                }

                val nalLength = nalEnd - nalStart
                if (nalLength <= 0) break
                
                val nalType = annexB[nalStart].toInt() and 0x1F

                // 【核心逻辑】：精准区分 SPS/PPS 和 视频大帧
                if (nalType == 7 || nalType == 8) {
                    // SPS(7) / PPS(8): 带上起始码，单独作为一个包发送
                    val fullNalStart = cursor // 从起始码开始
                    val fullNalLength = nalEnd - cursor // 包含起始码的长度
                    
                    // 官方抓包里，SPS/PPS的包长字段填的是这个包的长度本身
                    sendPacket(annexB, fullNalStart, fullNalLength, currentSeq, timestampMs, fullNalLength)
                } else {
                    // I帧(5) / P帧(1): 超过 4095 就切片
                    var offset = 0
                    while (offset < nalLength) {
                        val chunkSize = Math.min(4095, nalLength - offset)
                        // 官方抓包里，切片包的长度字段填的是这一整帧的绝对总大小
                        sendPacket(annexB, nalStart + offset, chunkSize, currentSeq, timestampMs, annexB.size)
                        offset += chunkSize
                    }
                }
                cursor = nalEnd
            }
            socket.getOutputStream().flush()
            
        } catch (e: Exception) {
            fail(e)
        }
    }

    // headerLen4：就是那个神秘的 4 字节（总帧长 / 单包长）
    private fun sendPacket(data: ByteArray, dataOffset: Int, dataLength: Int, seq: Short, ts: Long, headerLen4: Int) {
        // 总长 = 16(头) + 数据长 + 1(包尾)
        val totalLenField = 16 + dataLength + 1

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
