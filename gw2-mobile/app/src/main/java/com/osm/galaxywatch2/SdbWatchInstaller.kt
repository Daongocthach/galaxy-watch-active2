package com.osm.galaxywatch2

import android.content.Context
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin SDB (Smart Development Bridge) client over TCP (default port 26101)
 * for installing `osm_map_tizen.wgt` directly from Android onto Samsung Galaxy Watch Active 2.
 *
 * Prerequisites on Galaxy Watch Active 2:
 * 1. Developer Options enabled & Debugging = ON.
 * 2. Watch connected to the same Wi-Fi network as the phone.
 * 3. `.wgt` must be signed with a Tizen Author + Distributor certificate matching the watch's DUID.
 */
object SdbWatchInstaller {

    const val DEFAULT_SDB_PORT = 26101

    private const val A_SYNC = 0x434e5953 // "SYNC"
    private const val A_CNXN = 0x4e584e43 // "CNXN"
    private const val A_OPEN = 0x4e45504f // "OPEN"
    private const val A_OKAY = 0x59414b4f // "OKAY"
    private const val A_CLSE = 0x45534c43 // "CLSE"
    private const val A_WRTE = 0x45545257 // "WRTE"

    private const val SDB_VERSION = 0x01000000
    private const val MAX_PAYLOAD = 64 * 1024

    data class Packet(
        val cmd: Int,
        val arg0: Int,
        val arg1: Int,
        val data: ByteArray
    )

    fun installBundledWgt(
        context: Context,
        watchIp: String,
        port: Int = DEFAULT_SDB_PORT,
        onProgress: (String) -> Unit
    ): Result<String> {
        return runCatching {
            val wgtBytes = context.assets.open("osm_map_tizen.wgt").use { it.readBytes() }
            onProgress("Đang kết nối SDB tới $watchIp:$port...")
            Socket().use { socket ->
                socket.connect(InetSocketAddress(watchIp.trim(), port), 6000)
                socket.soTimeout = 20000
                val inp = socket.getInputStream()
                val out = socket.getOutputStream()

                // 1. CNXN handshake
                sendPacket(out, A_CNXN, SDB_VERSION, MAX_PAYLOAD, "host::features=shell_v2,cmd\u0000".toByteArray())
                val cnxn = readPacket(inp)
                if (cnxn.cmd != A_CNXN) {
                    error("Watch từ chối kết nối SDB (cmd=0x${cnxn.cmd.toString(16)}). Kiểm tra thông báo cho phép Debug trên mặt đồng hồ.")
                }

                // 2. Push .wgt via sync:SEND
                onProgress("Đang đẩy osm_map_tizen.wgt (${wgtBytes.size / 1024} KB)...")
                val localId = 1
                sendPacket(out, A_OPEN, localId, 0, "sync:\u0000".toByteArray())
                val openSync = readPacket(inp)
                if (openSync.cmd != A_OKAY) error("Không mở được kênh sync SDB")
                val remoteSyncId = openSync.arg0

                val remotePath = "/tmp/osm_map_tizen.wgt,0644"
                val sendHeader = syncHeader("SEND", remotePath.length) + remotePath.toByteArray(StandardCharsets.UTF_8)
                sendPacket(out, A_WRTE, localId, remoteSyncId, sendHeader)
                expectOkay(inp)

                var offset = 0
                val chunkMax = 32 * 1024
                while (offset < wgtBytes.size) {
                    val len = minOf(chunkMax, wgtBytes.size - offset)
                    val chunk = ByteArray(8 + len)
                    System.arraycopy(syncHeader("DATA", len), 0, chunk, 0, 8)
                    System.arraycopy(wgtBytes, offset, chunk, 8, len)
                    sendPacket(out, A_WRTE, localId, remoteSyncId, chunk)
                    expectOkay(inp)
                    offset += len
                }

                val mtimeSec = (System.currentTimeMillis() / 1000L).toInt()
                sendPacket(out, A_WRTE, localId, remoteSyncId, syncHeader("DONE", mtimeSec))
                expectOkay(inp)

                // Read sync status (OKAY or FAIL)
                val syncResult = readPacket(inp)
                if (syncResult.cmd == A_WRTE) {
                    sendPacket(out, A_OKAY, localId, remoteSyncId, ByteArray(0))
                    val statusTag = String(syncResult.data.take(4).toByteArray(), StandardCharsets.US_ASCII)
                    if (statusTag == "FAIL") {
                        val msg = String(syncResult.data.drop(8).toByteArray(), StandardCharsets.UTF_8)
                        error("Lỗi đẩy file lên watch: $msg")
                    }
                }
                sendPacket(out, A_CLSE, localId, remoteSyncId, ByteArray(0))

                // 3. Install via pkgcmd
                onProgress("Đang cài đặt gói .wgt trên đồng hồ (pkgcmd)...")
                val shellLocalId = 2
                val installCmd = "shell:pkgcmd -i -t wgt -p /tmp/osm_map_tizen.wgt -q\u0000"
                sendPacket(out, A_OPEN, shellLocalId, 0, installCmd.toByteArray(StandardCharsets.UTF_8))
                val openShell = readPacket(inp)
                if (openShell.cmd != A_OKAY) error("Không mở được shell SDB")
                val remoteShellId = openShell.arg0

                val log = StringBuilder()
                while (true) {
                    val pkt = readPacket(inp)
                    when (pkt.cmd) {
                        A_WRTE -> {
                            log.append(String(pkt.data, StandardCharsets.UTF_8))
                            sendPacket(out, A_OKAY, shellLocalId, remoteShellId, ByteArray(0))
                        }
                        A_CLSE -> {
                            sendPacket(out, A_CLSE, shellLocalId, remoteShellId, ByteArray(0))
                            break
                        }
                    }
                }

                val output = log.toString().trim()
                if (output.contains("val[ok]", ignoreCase = true) || output.isBlank()) {
                    "Cài thành công GW2 Maps lên đồng hồ!\n$output".trim()
                } else {
                    error("pkgcmd trả về:\n$output\n(Lưu ý: .wgt phải được ký bằng Tizen Author + Distributor certificate khớp DUID của đồng hồ)")
                }
            }
        }
    }

    private fun syncHeader(tag: String, value: Int): ByteArray {
        val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(tag.toByteArray(StandardCharsets.US_ASCII), 0, 4)
        buf.putInt(value)
        return buf.array()
    }

    private fun expectOkay(inp: InputStream) {
        val pkt = readPacket(inp)
        if (pkt.cmd != A_OKAY) {
            error("SDB sync không nhận được OKAY (cmd=0x${pkt.cmd.toString(16)})")
        }
    }

    private fun sendPacket(out: OutputStream, cmd: Int, arg0: Int, arg1: Int, data: ByteArray) {
        var csum = 0
        for (b in data) csum += (b.toInt() and 0xFF)
        val hdr = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(cmd)
        hdr.putInt(arg0)
        hdr.putInt(arg1)
        hdr.putInt(data.size)
        hdr.putInt(csum)
        hdr.putInt(cmd xor -1)
        out.write(hdr.array())
        if (data.isNotEmpty()) out.write(data)
        out.flush()
    }

    private fun readPacket(inp: InputStream): Packet {
        val hdrBytes = readExact(inp, 24)
        val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = hdr.int
        val arg0 = hdr.int
        val arg1 = hdr.int
        val len = hdr.int
        hdr.int // crc
        hdr.int // magic
        val data = if (len > 0) readExact(inp, len) else ByteArray(0)
        return Packet(cmd, arg0, arg1, data)
    }

    private fun readExact(inp: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = inp.read(buf, off, count - off)
            if (n < 0) error("Mất kết nối SDB với đồng hồ")
            off += n
        }
        return buf
    }
}
