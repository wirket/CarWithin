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

    // 一开始的探测包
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
            // 1. 先发探测包
            socket.getOutputStream().write(PROBE_PACKET)
            socket.getOutputStream().flush()
            Thread.sleep(180)
            // 2. 发第一次握手
            socket.getOutputStream().write(HANDSHAKE_PACKET)
            socket.getOutputStream().flush()
            handshakeStep = 1
            // 等待两次握手完成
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
                                // 帧移位，丢弃已解析完整包
                                System.arraycopy(buffer, i + totalLen, buffer, i, offset - (i + totalLen))
                                offset -= totalLen
                                continue
                            }
                        }
                        i++
                    }
                    // 修复：buffer 满才做压缩，防止半包被粗暴置 0 丢包
                    if (offset >= buffer.size - 100) {
                        val tmp = ByteArray(offset)
System.arraycopy(buffer, 0, tmp, 0, offset)
                        System.arraycopy(tmp, 0, buffer, 0, offset)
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
            if (annexB.isEmpty()) return

            var cursor = 0
            // 官方行为：SPS/PPS 与 IDR 共用同一个 seq，seq 按"帧"递增，不是按 send 调用递增。
            // 因此只有本次 buffer 里含切片 NAL(1~5) 时才推进 seq；纯配置包复用当前帧 seq。
            val currentSeq = if (containsSlice(annexB)) (frameSeq++).toShort() else frameSeq.toShort()
            val totalFrameSize = annexB.size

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

                // ==== 核心处理 1：SPS NAL type 7 ====
                if (nalType == 7) {
                    var ppsEnd = nalEnd
                    // 尝试找紧随 SPS 后的 PPS(type 8)，兼容中间多余 0 字节
                    if (nalEnd < annexB.size) {
                        var scanPos = nalEnd
                        while (scanPos < annexB.size && Avc.startLength(annexB, scanPos) == 0) {
                            scanPos++
                        }
                        if (scanPos < annexB.size) {
                            val nextPrefix = Avc.startLength(annexB, scanPos)
                            val nextNalType = annexB[scanPos + nextPrefix].toInt() and 0x1F
                            if (nextPrefix > 0 && nextNalType == 8) {
ppsEnd = scanPos + nextPrefix
                                while (ppsEnd < annexB.size && Avc.startLength(annexB, ppsEnd) == 0) {
                                    ppsEnd++
                                }
                            }
                        }
                    }
                    val configDataStart = cursor
                    val configDataLen = ppsEnd - cursor
                    sendPacket(annexB, configDataStart, configDataLen, currentSeq, timestampMs, configDataLen)
                    cursor = ppsEnd
                    continue
                }

                // ==== 核心处理 2：I/P 画面 NAL 分片，带 00 02 标记 ====
                val maxPayload = 4096
                var offset = 0
                while (offset < nalLength) {
                    val chunkSize = minOf(maxPayload, nalLength - offset)
                    // 【修复】totalLenField：cmd 开始到末尾 0x96 全部字节
                    // cmd(1)+sub(1)+seq(2)+ts(4)+totalFrameSize(4)+0002(2) = 14
// totalLenField = 14 + chunkSize + 1(0x96 尾字节)
                    val totalLenField = 14 + chunkSize + 1
                    val header = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN)
                    header.put(0x5a.toByte()).put(0xa5.toByte())
                    header.putShort(totalLenField.toShort())
                    header.put(0x03.toByte()).put(0x05.toByte())
                    header.putShort(currentSeq)
                    header.putInt((timestampMs and 0xFFFFFFFFL).toInt())
                    header.putInt(totalFrameSize)
                    header.put(0x00.toByte()).put(0x02.toByte())

                    val packet = ByteArray(18 + chunkSize + 1)
                    System.arraycopy(header.array(), 0, packet, 0, 18)
                    System.arraycopy(annexB, nalStart + offset, packet, 18, chunkSize)
                    packet[packet.size - 1] = 0x96.toByte()
                    socket.getOutputStream().write(packet)
                    offset += chunkSize
}
                cursor = nalEnd
            }
            socket.getOutputStream().flush()
        } catch (e: Exception) {
            fail(e)
        }
    }

    /**
     * 发送 SPS/PPS 配置包（不带 00 02 标记）
     * 【修复】总长度：cmd(1)+sub(1)+seq(2)+ts(4)+headerLen4(4) = 12 字节
     * totalLenField = 12 + dataLength + 1(0x96 尾)
     */
    private fun sendPacket(data: ByteArray, dataOffset: Int, dataLength: Int, seq: Short, ts: Long, headerLen4: Int) {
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

    /** 扫描 Annex-B 里是否存在切片 NAL（type 1~5），用于判断是否推进帧序号 */
    private fun containsSlice(annexB: ByteArray): Boolean {
        var i = 0
        while (i < annexB.size) {
            val prefix = Avc.startLength(annexB, i)
            if (prefix == 0) {
                i++
                continue
            }
            val nalStart = i + prefix
            if (nalStart >= annexB.size) return false
            val type = annexB[nalStart].toInt() and 0x1F
            if (type in 1..5) return true
            i = nalStart + 1
        }
        return false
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
