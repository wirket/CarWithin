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
    private var gopSeq = 0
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
        try {
            checkHealth()
            if (annexB.isEmpty()) return

            var cursor = 0
            if (Avc.hasNal(annexB, 5)) gopSeq = 0 else gopSeq++
            val seq16 = (((gopSeq and 0xFF) shl 8) or 0x6b).toShort()
            val totalFrameSize = annexB.size

            while (cursor < annexB.size) {
                val prefix = Avc.startLength(annexB, cursor)
                if (prefix == 0) { cursor++; continue }
                val nalStart = cursor + prefix
                var nalEnd = nalStart
                while (nalEnd < annexB.size && Avc.startLength(annexB, nalEnd) == 0) { nalEnd++ }
                val nalLength = nalEnd - nalStart
                if (nalLength <= 0) break
                val nalType = annexB[nalStart].toInt() and 0x1F
                
                if (nalType == 9 || nalType == 6) { cursor = nalEnd; continue }

                if (nalType == 7) {
                    var ppsEnd = nalEnd
                    if (nalEnd < annexB.size) {
                        var scanPos = nalEnd
                        while (scanPos < annexB.size && Avc.startLength(annexB, scanPos) == 0) { scanPos++ }
                        if(scanPos < annexB.size){
                            val nextPrefix = Avc.startLength(annexB, scanPos)
                            val nextNalType = annexB[scanPos + nextPrefix].toInt() and 0x1F
                            if (nextPrefix > 0 && nextNalType == 8) {
                                ppsEnd = scanPos + nextPrefix
                                while (ppsEnd < annexB.size && Avc.startLength(annexB, ppsEnd) == 0) { ppsEnd++ }
                            }
                        }
                    }
                    val configDataStart = cursor
                    val configDataLen = ppsEnd - cursor
                    sendPacket(annexB, configDataStart, configDataLen, seq16, timestampMs, configDataLen)
                    cursor = ppsEnd
                    continue
                }

                val maxPayload = 4093
                var offset = 0
                val totalChunks = (nalLength + maxPayload - 1) / maxPayload
                var chunkIdx = 0

                while (offset < nalLength) {
                    val chunkSize = minOf(maxPayload, nalLength - offset)
                    val totalLenField = 14 + chunkSize + 1
                    
                    val header = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN)
                    header.put(0x5a.toByte()).put(0xa5.toByte())
                    header.putShort(totalLenField.toShort())
                    header.put(0x03.toByte()).put(0x05.toByte())
                    header.putShort(seq16)
                    
                    val tsInt = (timestampMs and 0xFFFFFFFFL).toInt()
                    header.put((tsInt and 0xFF).toByte())
                    header.put(((tsInt shr 8) and 0xFF).toByte())
                    header.put(((tsInt shr 16) and 0xFF).toByte())
                    header.put(((tsInt shr 24) and 0xFF).toByte())
                    
                    header.putInt(totalFrameSize)
                    
                    val remaining = totalChunks - 1 - chunkIdx
                    header.put((chunkIdx and 0xFF).toByte())
                    header.put((remaining and 0xFF).toByte())

                    val startCodeLen = if (chunkIdx == 0) 4 else 0
                    val packetData = ByteArray(startCodeLen + chunkSize)
                    
                    if (chunkIdx == 0) {
                        packetData[0] = 0x00; packetData[1] = 0x00; packetData[2] = 0x00; packetData[3] = 0x01
                    }
                    System.arraycopy(annexB, nalStart + offset, packetData, startCodeLen, chunkSize)

                    val packet = ByteArray(18 + packetData.size + 1)
                    System.arraycopy(header.array(), 0, packet, 0, 18)
                    System.arraycopy(packetData, 0, packet, 18, packetData.size)
                    packet[packet.size - 1] = 0x96.toByte()
                    
                    socket.getOutputStream().write(packet)
                    offset += chunkSize
                    chunkIdx++
                }
                cursor = nalEnd
            }
            socket.getOutputStream().flush()

        } catch (e: Exception) {
            Log.e("NiuConnection","send exception", e)
            fail(e)
        }
    }

    private fun sendPacket(data: ByteArray, dataOffset: Int, dataLength: Int, seq: Short, ts: Long, headerLen4: Int) {
        val totalLenField = 14 + dataLength + 1
        val header = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN)
        header.put(0x5a.toByte()).put(0xa5.toByte())
        header.putShort(totalLenField.toShort())
        header.put(0x03.toByte()).put(0x05.toByte())
        header.putShort(seq)
        
        val tsInt = (ts and 0xFFFFFFFFL).toInt()
        header.put((tsInt and 0xFF).toByte())
        header.put(((tsInt shr 8) and 0xFF).toByte())
        header.put(((tsInt shr 16) and 0xFF).toByte())
        header.put(((tsInt shr 24) and 0xFF).toByte())
        
        header.putInt(headerLen4)
        
        // 标志位 00 02
        header.put(0x00.toByte()).put(0x02.toByte())

        val packet = ByteArray(18 + dataLength + 1)
        System.arraycopy(header.array(), 0, packet, 0, 18)
        System.arraycopy(data, dataOffset, packet, 18, dataLength)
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
        try { socket.close() } catch (_: Exception) {}
    }
}
