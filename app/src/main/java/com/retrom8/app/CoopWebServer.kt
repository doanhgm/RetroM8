package com.retrom8.app

import android.util.Base64
import android.view.KeyEvent
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class CoopWebServer(
    private val system: String,
    private val gameName: String,
    private val accentHex: String,
    private val onP2Key: (keyCode: Int, pressed: Boolean) -> Unit,
    private val onPlayerCountChanged: (count: Int) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val activeSockets = CopyOnWriteArraySet<Socket>()

    private val latestFrame = AtomicReference<ByteArray?>(null)
    private val frameVersion = AtomicLong(0L)
    private val frameLock = ReentrantLock()
    private val frameCondition = frameLock.newCondition()

    private val streamWatchers = AtomicInteger(0)
    private val playerConnections = AtomicInteger(0)

    private var serverSocket: ServerSocket? = null
    var port: Int = 8088
        private set

    fun start(): String? {
        if (running.get()) return getUrl()
        var bound: ServerSocket? = null
        for (p in 8088..8098) {
            bound = runCatching { ServerSocket(p) }.getOrNull()
            if (bound != null) {
                port = p
                break
            }
        }
        val ss = bound ?: return null
        serverSocket = ss
        running.set(true)

        executor.execute {
            while (running.get()) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                activeSockets.add(client)
                executor.execute { handleClient(client) }
            }
        }
        return getUrl()
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        frameLock.withLock { frameCondition.signalAll() }
        activeSockets.forEach { runCatching { it.close() } }
        activeSockets.clear()
        streamWatchers.set(0)
        if (playerConnections.getAndSet(0) != 0) {
            onPlayerCountChanged(0)
        }
        executor.shutdownNow()
    }

    fun isRunning(): Boolean = running.get()

    fun hasStreamWatchers(): Boolean = running.get() && streamWatchers.get() > 0

    fun playerCount(): Int = playerConnections.get()

    fun getUrl(): String {
        val ip = findLocalIpv4() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    fun pushFrame(jpegBytes: ByteArray) {
        if (!running.get()) return
        latestFrame.set(jpegBytes)
        frameVersion.incrementAndGet()
        frameLock.withLock { frameCondition.signalAll() }
    }

    private fun findLocalIpv4(): String? {
        var fallback: String? = null
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase(Locale.US)
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val headerBlock = readHttpHeaderBlock(input) ?: return
            val lines = headerBlock.split("\r\n")
            val reqLine = lines.firstOrNull()?.split(" ") ?: return
            val path = (reqLine.getOrNull(1) ?: "/").substringBefore("?")

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    headers[lines[i].substring(0, idx).trim().lowercase(Locale.US)] =
                        lines[i].substring(idx + 1).trim()
                }
            }

            when {
                path == "/ws" && headers["upgrade"]?.equals("websocket", ignoreCase = true) == true -> {
                    handleWebSocket(socket, input, output, headers["sec-websocket-key"] ?: return)
                }
                path == "/stream" -> handleMjpegStream(socket, output)
                path == "/" || path == "/index.html" -> {
                    val html = buildControllerHtml().toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: text/html; charset=utf-8\r\n" +
                        "Content-Length: ${html.size}\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    output.write(resp.toByteArray(Charsets.US_ASCII))
                    output.write(html)
                    output.flush()
                }
                else -> {
                    val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    output.write(resp.toByteArray(Charsets.US_ASCII))
                    output.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun readHttpHeaderBlock(input: InputStream): String? {
        val buf = ByteArrayOutputStream(512)
        var state = 0
        while (buf.size() < 8192) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            state = when (state) {
                0 -> if (b == 13) 1 else 0
                1 -> if (b == 10) 2 else if (b == 13) 1 else 0
                2 -> if (b == 13) 3 else 0
                3 -> if (b == 10) 4 else if (b == 13) 1 else 0
                else -> 0
            }
            if (state == 4) return buf.toString("ISO-8859-1")
        }
        return null
    }

    private fun handleMjpegStream(socket: Socket, output: OutputStream) {
        streamWatchers.incrementAndGet()
        try {
            socket.soTimeout = 0
            val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=retrom8frame\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()

            var lastSent = -1L
            while (running.get() && !socket.isClosed) {
                var frame: ByteArray? = null
                var ver = frameVersion.get()
                if (ver == lastSent || latestFrame.get() == null) {
                    frameLock.withLock {
                        if (running.get() && frameVersion.get() == lastSent) {
                            runCatching { frameCondition.await(400L, TimeUnit.MILLISECONDS) }
                        }
                    }
                    ver = frameVersion.get()
                }
                if (!running.get()) break
                if (ver != lastSent) {
                    frame = latestFrame.get()
                    lastSent = ver
                }
                if (frame != null && frame.isNotEmpty()) {
                    val partHeader = "--retrom8frame\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.size}\r\n\r\n"
                    output.write(partHeader.toByteArray(Charsets.US_ASCII))
                    output.write(frame)
                    output.write("\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }
            }
        } catch (_: Exception) {
        } finally {
            streamWatchers.decrementAndGet()
        }
    }

    private fun handleWebSocket(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        wsKey: String
    ) {
        val acceptRaw = MessageDigest.getInstance("SHA-1")
            .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        val accept = Base64.encodeToString(acceptRaw, Base64.NO_WRAP)

        val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(handshake.toByteArray(Charsets.US_ASCII))
        output.flush()

        val heldKeys = HashSet<Int>()
        onPlayerCountChanged(playerConnections.incrementAndGet())

        try {
            val dis = DataInputStream(input)
            while (running.get() && !socket.isClosed) {
                val b0 = dis.readUnsignedByte()
                val b1 = dis.readUnsignedByte()
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = dis.readUnsignedShort().toLong()
                else if (len == 127L) len = dis.readLong()
                if (len < 0 || len > 16384) break

                val mask = if (masked) ByteArray(4).also { dis.readFully(it) } else null
                val payload = ByteArray(len.toInt())
                if (payload.isNotEmpty()) dis.readFully(payload)
                if (mask != null) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                    }
                }

                when (opcode) {
                    0x8 -> break
                    0x9 -> if (payload.size <= 125) {
                        output.write(0x8A)
                        output.write(payload.size)
                        output.write(payload)
                        output.flush()
                    }
                    0x1 -> {
                        val msg = String(payload, Charsets.UTF_8).trim()
                        if (msg == "REL") {
                            releaseAll(heldKeys)
                        } else if (msg.length >= 3 && msg[1] == ':') {
                            val pressed = msg[0] == 'D'
                            val keyCode = mapButtonToKeyCode(msg.substring(2))
                            if (keyCode != 0) {
                                if (pressed && heldKeys.add(keyCode)) onP2Key(keyCode, true)
                                else if (!pressed && heldKeys.remove(keyCode)) onP2Key(keyCode, false)
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            releaseAll(heldKeys)
            onPlayerCountChanged(playerConnections.decrementAndGet().coerceAtLeast(0))
        }
    }

    private fun releaseAll(heldKeys: MutableSet<Int>) {
        if (heldKeys.isEmpty()) return
        val copy = heldKeys.toList()
        heldKeys.clear()
        copy.forEach { onP2Key(it, false) }
    }

    private fun mapButtonToKeyCode(name: String): Int = when (name) {
        "UP" -> KeyEvent.KEYCODE_DPAD_UP
        "DOWN" -> KeyEvent.KEYCODE_DPAD_DOWN
        "LEFT" -> KeyEvent.KEYCODE_DPAD_LEFT
        "RIGHT" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "A" -> KeyEvent.KEYCODE_BUTTON_A
        "B" -> KeyEvent.KEYCODE_BUTTON_B
        "X" -> KeyEvent.KEYCODE_BUTTON_X
        "Y" -> KeyEvent.KEYCODE_BUTTON_Y
        "L1" -> KeyEvent.KEYCODE_BUTTON_L1
        "L2" -> KeyEvent.KEYCODE_BUTTON_L2
        "R1" -> KeyEvent.KEYCODE_BUTTON_R1
        "R2" -> KeyEvent.KEYCODE_BUTTON_R2
        "SELECT" -> KeyEvent.KEYCODE_BUTTON_SELECT
        "START" -> KeyEvent.KEYCODE_BUTTON_START
        else -> 0
    }

    private fun escapeHtml(s: String): String {
        val out = StringBuilder(s.length)
        for (ch in s) {
            val code = ch.code
            if (code == 34 || code == 38 || code == 39 || code == 60 || code == 62) {
                out.append(' ')
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun buildControllerHtml(): String {
        val safeName = escapeHtml(gameName)
        val isPs1 = system == "PS1"
        val isSnes = system == "SNES"
        val isGba = system == "GBA"
        val isNes = system == "NES"

        val leftTopHtml = when {
            isPs1 -> "<div class='row'><button class='sh' data-k='L2'>L2</button><button class='sh' data-k='L1'>L1</button></div><div class='row'><button class='meta' data-k='SELECT'>SELECT</button></div>"
            isSnes || isGba -> "<div class='row'><button class='sh' style='flex:1.35' data-k='L1'>L</button><button class='sh sub' style='flex:1' data-k='SELECT'>SELECT</button></div>"
            else -> "<div class='row'><button class='sh sub' data-k='SELECT'>SELECT</button></div>"
        }
        val rightTopHtml = when {
            isPs1 -> "<div class='row'><button class='sh' data-k='R1'>R1</button><button class='sh' data-k='R2'>R2</button></div><div class='row'><button class='meta' data-k='START'>START</button></div>"
            isSnes || isGba -> "<div class='row'><button class='sh sub' style='flex:1' data-k='START'>START</button><button class='sh' style='flex:1.35' data-k='R1'>R</button></div>"
            else -> "<div class='row'><button class='sh sub' data-k='START'>START</button></div>"
        }

        val lblTop = if (isPs1) "△" else if (isNes || isGba) "TA" else "X"
        val lblLeft = if (isPs1) "□" else if (isNes || isGba) "TB" else "Y"
        val lblRight = if (isPs1) "○" else "A"
        val lblBottom = if (isPs1) "×" else "B"
        val keyTop = if (isNes || isGba) "TA" else "X"
        val keyLeft = if (isNes || isGba) "TB" else "Y"
        val badge = if (isGba) "XEM CHUNG (GBA)" else "P2 • $system"

        val sb = StringBuilder(8192)
        sb.appendLine("<!DOCTYPE html><html lang='vi'><head><meta charset='utf-8'>")
        sb.appendLine("<meta name='viewport' content='width=device-width,initial-scale=1,minimum-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover'>")
        sb.appendLine("<meta name='apple-mobile-web-app-capable' content='yes'>")
        sb.appendLine("<meta name='apple-mobile-web-app-status-bar-style' content='black-translucent'>")
        sb.append("<title>RetroM8 2P - ").append(safeName).appendLine("</title><style>")
        sb.appendLine(":root{--vw:100vw;--vh:100dvh;--side-w:168px;--pad:140px;--sh-h:30px;--meta-h:24px;--pad-pb:10px;--fs-sh:12px;--fs-meta:10.5px;--fs-btn:16px;--fs-arm:13px}")
        sb.appendLine("*{box-sizing:border-box;-webkit-touch-callout:none;-webkit-user-select:none;user-select:none;-webkit-tap-highlight-color:transparent;touch-action:none}")
        sb.appendLine(".allow-tap{touch-action:manipulation}")
        sb.appendLine("html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;position:fixed;inset:0;background:#09090d;color:#fff;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif;-webkit-text-size-adjust:100%}")
        sb.appendLine(".wrap{position:fixed;top:0;left:0;width:var(--vw);height:var(--vh);display:flex;padding:env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left);overflow:hidden}")
        sb.appendLine(".side{width:var(--side-w);height:100%;display:flex;flex-direction:column;justify-content:flex-start;padding:4px 5px var(--pad-pb) 5px;gap:5px;flex-shrink:0;min-height:0}")
        sb.appendLine(".center{flex:1;min-width:0;min-height:0;height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;position:relative;padding:2px}")
        sb.appendLine(".wrap.port{flex-wrap:wrap;align-content:flex-start}")
        sb.appendLine(".wrap.port .center{order:-1;width:100%;flex:none;height:47%}")
        sb.appendLine(".wrap.port .side{width:50%;height:53%}")
        sb.appendLine(".topbar{position:absolute;top:4px;left:4px;right:4px;display:flex;justify-content:space-between;align-items:center;font-size:10px;z-index:5;pointer-events:none}")
        sb.appendLine(".pill{background:rgba(14,14,22,.68);border:1px solid rgba(255,255,255,.16);border-radius:99px;padding:2px 7px;display:flex;align-items:center;gap:5px;pointer-events:auto}")
        sb.appendLine(".dot{width:7px;height:7px;border-radius:50%;background:#ef4444;display:inline-block}.dot.ok{background:#22c55e}")
        sb.appendLine(".fsbtn{background:rgba(18,18,28,.72);color:#e2e2ee;border:1px solid rgba(255,255,255,.18);border-radius:7px;padding:3px 7px;font-size:10px;font-weight:700;pointer-events:auto}")
        sb.appendLine("#screen{width:100%;height:100%;max-height:100%;object-fit:contain;background:#000;border-radius:6px;border:1px solid #22222c;image-rendering:pixelated;image-rendering:crisp-edges}")
        sb.appendLine(".row{display:flex;gap:4px;width:100%;flex-shrink:0}")
        sb.appendLine(".sh,.meta{flex:1;height:var(--sh-h);background:#22222c;color:#fff;border:1.5px solid #444456;border-radius:9px;font-weight:700;font-size:var(--fs-sh);display:flex;align-items:center;justify-content:center;padding:0;line-height:1;white-space:nowrap}")
        sb.appendLine(".sh.sub{color:#d8d8e8;font-size:var(--fs-meta)}")
        sb.appendLine(".meta{height:var(--meta-h);font-size:var(--fs-meta);color:#d8d8e8}")
        sb.append(".sh.on,.meta.on,.arm.on{background:").append(accentHex).appendLine(";border-color:#fff;color:#fff}")
        sb.appendLine(".padzone{flex:1;display:flex;align-items:center;justify-content:center;min-height:0;overflow:hidden}")
        sb.appendLine(".dpad{position:relative;width:var(--pad);height:var(--pad)}")
        sb.appendLine(".arm{position:absolute;background:#23232e;border:1.5px solid #454558;border-radius:9px;display:flex;align-items:center;justify-content:center;color:#9ea0b6;font-size:var(--fs-arm);font-weight:700;pointer-events:none}")
        sb.appendLine(".arm.u{top:0;left:33%;width:34%;height:38%}.arm.d{bottom:0;left:33%;width:34%;height:38%}")
        sb.appendLine(".arm.l{left:0;top:33%;width:38%;height:34%}.arm.r{right:0;top:33%;width:38%;height:34%}")
        sb.appendLine(".arm.c{left:33%;top:33%;width:34%;height:34%;border:none;border-radius:0;background:#23232e}")
        sb.appendLine(".abxy{position:relative;width:var(--pad);height:var(--pad)}")
        sb.appendLine(".btn{position:absolute;width:39%;height:39%;border-radius:50%;border:2px solid rgba(255,255,255,.35);color:#fff;font-weight:800;font-size:var(--fs-btn);display:flex;align-items:center;justify-content:center;background:#282836;padding:0;line-height:1}")
        sb.appendLine(".btn.top{top:0;left:30.5%;background:#2d4a7a}.btn.left{left:0;top:30.5%;background:#3a6b48}")
        sb.appendLine(".btn.right{right:0;top:30.5%;background:#9e2a3b}.btn.bottom{bottom:0;left:30.5%;background:#9c6b1f}")
        sb.appendLine(".btn.on{filter:brightness(1.45);border-color:#fff;transform:scale(.94)}")
        sb.appendLine(".hint{position:fixed;inset:0;background:rgba(8,8,12,.94);z-index:20;display:none;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:20px;gap:10px}")
        sb.appendLine(".hint.open{display:flex}")
        sb.append(".hint button{background:").append(accentHex).appendLine(";color:#fff;border:none;border-radius:10px;padding:9px 18px;font-weight:700;font-size:13.5px}")
        sb.appendLine("@media (orientation:portrait){.hint.rot{display:flex}}")
        sb.appendLine("</style></head><body>")
        sb.appendLine("<div id='rotHint' class='hint rot'><div style='font-size:32px'>📱↻</div><div style='font-size:16px;font-weight:700'>Xoay ngang điện thoại để chơi P2</div><div style='font-size:12.5px;color:#b8b8c8'>Màn hình game + tay cầm sẽ bung rộng và căn vừa ngón cái</div><button id='btnPortrait' class='allow-tap'>Vẫn chơi màn dọc</button></div>")
        sb.appendLine("<div id='fsTip' class='hint'><div style='font-size:15px;font-weight:700'>Ẩn thanh địa chỉ trên Safari iPhone</div><div style='font-size:12.5px;color:#d0d0e0;max-width:340px;line-height:1.5'>1) <b>Ẩn nhanh:</b> Bấm biểu tượng góc trái thanh địa chỉ → chọn <b>Ẩn thanh công cụ</b>.<br>2) <b>Full màn 100%:</b> Bấm <b>Chia sẻ (↑)</b> → <b>Thêm vào MH chính</b> rồi mở từ biểu tượng mới tạo.</div><button id='btnCloseTip' class='allow-tap'>Đã hiểu</button></div>")
        sb.appendLine("<div id='wrap' class='wrap'><div class='side'>")
        sb.appendLine(leftTopHtml)
        sb.appendLine("<div class='padzone'><div id='dpad' class='dpad'><div id='du' class='arm u'>▲</div><div id='dd' class='arm d'>▼</div><div id='dl' class='arm l'>◀</div><div id='dr' class='arm r'>▶</div><div class='arm c'></div></div></div></div>")
        sb.appendLine("<div class='center'><div class='topbar'>")
        sb.append("<div class='pill'><span id='dot' class='dot'></span><span id='st'>").append(badge).appendLine("</span></div>")
        sb.appendLine("<button id='btnFs' class='fsbtn allow-tap'>⛶ Toàn màn</button></div><img id='screen' src='/stream' alt='RetroM8'></div>")
        sb.appendLine("<div class='side'>")
        sb.appendLine(rightTopHtml)
        sb.appendLine("<div class='padzone'><div class='abxy'>")
        sb.append("<button class='btn top' data-k='").append(keyTop).append("'>").append(lblTop).appendLine("</button>")
        sb.append("<button class='btn left' data-k='").append(keyLeft).append("'>").append(lblLeft).appendLine("</button>")
        sb.append("<button class='btn right' data-k='A'>").append(lblRight).appendLine("</button>")
        sb.append("<button class='btn bottom' data-k='B'>").append(lblBottom).appendLine("</button>")
        sb.appendLine("</div></div></div></div><script>")
        sb.append("var isGba=").append(isGba).append(",isPs1=").append(isPs1).appendLine(";")
        sb.appendLine("var wrap=document.getElementById('wrap');")
        sb.appendLine("function clamp(v,mn,mx){return Math.max(mn,Math.min(mx,v));}")
        sb.appendLine("function syncVp(){")
        sb.appendLine("  var vv=window.visualViewport;")
        sb.appendLine("  var w=Math.floor(vv?vv.width:window.innerWidth);")
        sb.appendLine("  var h=Math.floor(vv?vv.height:window.innerHeight);")
        sb.appendLine("  var stEl=document.documentElement.style;")
        sb.appendLine("  stEl.setProperty('--vw',w+'px');stEl.setProperty('--vh',h+'px');")
        sb.appendLine("  var cs=getComputedStyle(wrap);")
        sb.appendLine("  var pl=parseFloat(cs.paddingLeft)||0,pr=parseFloat(cs.paddingRight)||0;")
        sb.appendLine("  var pt=parseFloat(cs.paddingTop)||0,pb=parseFloat(cs.paddingBottom)||0;")
        sb.appendLine("  var iw=Math.max(240,w-pl-pr),ih=Math.max(170,h-pt-pb);")
        sb.appendLine("  var sideW,shH,metaH,padPb,padSize;")
        sb.appendLine("  if(ih>iw){")
        sb.appendLine("    wrap.classList.add('port');")
        sb.appendLine("    sideW=Math.floor(iw/2);")
        sb.appendLine("    var ch=Math.floor(ih*0.53);")
        sb.appendLine("    shH=Math.round(clamp(ch*0.13,24,38));")
        sb.appendLine("    metaH=Math.round(clamp(ch*0.10,20,30));")
        sb.appendLine("    padPb=10;")
        sb.appendLine("    var topU=isPs1?(shH+metaH+14):(shH+10);")
        sb.appendLine("    var pzH=Math.max(82,ch-topU-padPb-8);")
        sb.appendLine("    padSize=Math.round(clamp(Math.min(sideW-18,pzH*0.88),88,176));")
        sb.appendLine("  }else{")
        sb.appendLine("    wrap.classList.remove('port');")
        sb.appendLine("    var asp=isGba?1.5:1.3333;")
        sb.appendLine("    var minS=Math.max(122,Math.min(iw*0.24,ih*0.46));")
        sb.appendLine("    var maxS=Math.min(235,iw*0.30);")
        sb.appendLine("    var freeS=Math.floor((iw-ih*asp)/2);")
        sb.appendLine("    sideW=Math.round(clamp(freeS,minS,maxS));")
        sb.appendLine("    shH=Math.round(clamp(ih*(isPs1?0.115:0.135),24,38));")
        sb.appendLine("    metaH=Math.round(clamp(ih*0.095,20,30));")
        sb.appendLine("    padPb=Math.round(clamp(ih*0.05,8,20));")
        sb.appendLine("    var topU2=isPs1?(shH+metaH+14):(shH+10);")
        sb.appendLine("    var pzH2=Math.max(76,ih-topU2-padPb-8);")
        sb.appendLine("    padSize=Math.round(clamp(Math.min(sideW-14,pzH2*0.92),82,178));")
        sb.appendLine("  }")
        sb.appendLine("  stEl.setProperty('--side-w',sideW+'px');")
        sb.appendLine("  stEl.setProperty('--sh-h',shH+'px');")
        sb.appendLine("  stEl.setProperty('--meta-h',metaH+'px');")
        sb.appendLine("  stEl.setProperty('--pad-pb',padPb+'px');")
        sb.appendLine("  stEl.setProperty('--pad',padSize+'px');")
        sb.appendLine("  stEl.setProperty('--fs-sh',Math.round(clamp(shH*0.39,10,14))+'px');")
        sb.appendLine("  stEl.setProperty('--fs-meta',Math.round(clamp(metaH*0.40,9,12.5))+'px');")
        sb.appendLine("  stEl.setProperty('--fs-btn',Math.round(clamp(padSize*0.125,12,20))+'px');")
        sb.appendLine("  stEl.setProperty('--fs-arm',Math.round(clamp(padSize*0.105,11,17))+'px');")
        sb.appendLine("  window.scrollTo(0,0);")
        sb.appendLine("}")
        sb.appendLine("syncVp();window.addEventListener('resize',syncVp);window.addEventListener('orientationchange',function(){setTimeout(syncVp,120);setTimeout(syncVp,380);});")
        sb.appendLine("if(window.visualViewport){window.visualViewport.addEventListener('resize',syncVp);window.visualViewport.addEventListener('scroll',syncVp);}")
        sb.appendLine("['gesturestart','gesturechange','gestureend'].forEach(function(ev){document.addEventListener(ev,function(e){e.preventDefault();},{passive:false});});")
        sb.appendLine("document.addEventListener('dblclick',function(e){e.preventDefault();},{passive:false});")
        sb.appendLine("document.addEventListener('touchstart',function(e){if(e.touches.length>1){e.preventDefault();}},{passive:false});")
        sb.appendLine("var lastTap=0;document.addEventListener('touchend',function(e){if(e.target&&e.target.closest&&e.target.closest('.allow-tap'))return;var n=Date.now();if(n-lastTap<=350){e.preventDefault();}lastTap=n;},{passive:false});")
        sb.appendLine("var ws=null,dot=document.getElementById('dot'),st=document.getElementById('st');")
        sb.append("var baseLabel='").append(badge).appendLine("';")
        sb.appendLine("var turboTimers={TA:null,TB:null},turboState={TA:false,TB:false};")
        sb.appendLine("document.getElementById('btnPortrait').addEventListener('click',function(){document.getElementById('rotHint').classList.remove('rot');syncVp();});")
        sb.appendLine("document.getElementById('btnCloseTip').addEventListener('click',function(){document.getElementById('fsTip').classList.remove('open');});")
        sb.appendLine("document.getElementById('btnFs').addEventListener('click',function(){var el=document.documentElement;if(el.requestFullscreen){el.requestFullscreen().catch(function(){document.getElementById('fsTip').classList.add('open');});}else if(el.webkitRequestFullscreen){el.webkitRequestFullscreen();}else{document.getElementById('fsTip').classList.add('open');}});")
        sb.appendLine("function sendRaw(s){if(ws&&ws.readyState===1){ws.send(s);}}")
        sb.appendLine("function setKey(k,on){")
        sb.appendLine("  if(k==='TA'||k==='TB'){var t=(k==='TA')?'A':'B';")
        sb.appendLine("    if(on){if(!turboTimers[k]){turboState[k]=true;sendRaw('D:'+t);turboTimers[k]=setInterval(function(){turboState[k]=!turboState[k];sendRaw((turboState[k]?'D:':'U:')+t);},55);}}")
        sb.appendLine("    else{if(turboTimers[k]){clearInterval(turboTimers[k]);turboTimers[k]=null;}sendRaw('U:'+t);}return;}")
        sb.appendLine("  sendRaw((on?'D:':'U:')+k);}")
        sb.appendLine("function connectWs(){var p=(location.protocol==='https:')?'wss://':'ws://';ws=new WebSocket(p+location.host+'/ws');")
        sb.appendLine("  ws.onopen=function(){dot.classList.add('ok');st.textContent=baseLabel;};")
        sb.appendLine("  ws.onclose=function(){dot.classList.remove('ok');st.textContent='Mất kết nối...';setTimeout(connectWs,1200);};")
        sb.appendLine("  ws.onerror=function(){try{ws.close();}catch(e){}};}")
        sb.appendLine("connectWs();var img=document.getElementById('screen');img.onerror=function(){setTimeout(function(){img.src='/stream?t='+Date.now();},1200);};")
        sb.appendLine("var btns=document.querySelectorAll('[data-k]');for(var i=0;i<btns.length;i++){(function(el){var k=el.getAttribute('data-k'),ac=false,tids={};")
        sb.appendLine("  function setOn(v){if(ac!==v){ac=v;if(v)el.classList.add('on');else el.classList.remove('on');setKey(k,v);}}")
        sb.appendLine("  el.addEventListener('touchstart',function(e){e.preventDefault();for(var j=0;j<e.changedTouches.length;j++){tids[e.changedTouches[j].identifier]=1;}setOn(true);},{passive:false});")
        sb.appendLine("  function tEnd(e){e.preventDefault();for(var j=0;j<e.changedTouches.length;j++){delete tids[e.changedTouches[j].identifier];}if(Object.keys(tids).length===0)setOn(false);}")
        sb.appendLine("  el.addEventListener('touchend',tEnd,{passive:false});el.addEventListener('touchcancel',tEnd,{passive:false});")
        sb.appendLine("  el.addEventListener('mousedown',function(e){e.preventDefault();setOn(true);});")
        sb.appendLine("  el.addEventListener('mouseup',function(e){e.preventDefault();setOn(false);});")
        sb.appendLine("  el.addEventListener('mouseleave',function(){if(ac)setOn(false);});})(btns[i]);}")
        sb.appendLine("var dpad=document.getElementById('dpad'),dEls={UP:document.getElementById('du'),DOWN:document.getElementById('dd'),LEFT:document.getElementById('dl'),RIGHT:document.getElementById('dr')};")
        sb.appendLine("var curD={UP:false,DOWN:false,LEFT:false,RIGHT:false},dpTid=null,dpMouse=false;")
        sb.appendLine("function applyD(nx){['UP','DOWN','LEFT','RIGHT'].forEach(function(d){if(curD[d]!==nx[d]){curD[d]=nx[d];if(nx[d])dEls[d].classList.add('on');else dEls[d].classList.remove('on');setKey(d,nx[d]);}});}")
        sb.appendLine("function updD(cx,cy){var r=dpad.getBoundingClientRect(),dx=cx-(r.left+r.width/2),dy=cy-(r.top+r.height/2),dist=Math.sqrt(dx*dx+dy*dy),nx={UP:false,DOWN:false,LEFT:false,RIGHT:false};")
        sb.appendLine("  if(dist>r.width*0.11){var a=Math.atan2(dy,dx)*180/Math.PI;if(a>=-157.5&&a<=-22.5)nx.UP=true;if(a>=22.5&&a<=157.5)nx.DOWN=true;if(a>=-67.5&&a<=67.5)nx.RIGHT=true;if(a>=112.5||a<=-112.5)nx.LEFT=true;}applyD(nx);}")
        sb.appendLine("dpad.addEventListener('touchstart',function(e){e.preventDefault();if(dpTid===null&&e.changedTouches.length>0){var t=e.changedTouches[0];dpTid=t.identifier;updD(t.clientX,t.clientY);}},{passive:false});")
        sb.appendLine("dpad.addEventListener('touchmove',function(e){e.preventDefault();for(var j=0;j<e.changedTouches.length;j++){if(e.changedTouches[j].identifier===dpTid){updD(e.changedTouches[j].clientX,e.changedTouches[j].clientY);break;}}},{passive:false});")
        sb.appendLine("function endDT(e){e.preventDefault();for(var j=0;j<e.changedTouches.length;j++){if(e.changedTouches[j].identifier===dpTid){dpTid=null;applyD({UP:false,DOWN:false,LEFT:false,RIGHT:false});break;}}}")
        sb.appendLine("dpad.addEventListener('touchend',endDT,{passive:false});dpad.addEventListener('touchcancel',endDT,{passive:false});")
        sb.appendLine("dpad.addEventListener('mousedown',function(e){e.preventDefault();dpMouse=true;updD(e.clientX,e.clientY);});")
        sb.appendLine("window.addEventListener('mousemove',function(e){if(dpMouse)updD(e.clientX,e.clientY);});")
        sb.appendLine("window.addEventListener('mouseup',function(){if(dpMouse){dpMouse=false;applyD({UP:false,DOWN:false,LEFT:false,RIGHT:false});}});")
        sb.appendLine("var kb={ArrowUp:'UP',KeyW:'UP',ArrowDown:'DOWN',KeyS:'DOWN',ArrowLeft:'LEFT',KeyA:'LEFT',ArrowRight:'RIGHT',KeyD:'RIGHT',KeyK:'A',KeyZ:'A',KeyJ:'B',KeyX:'B',KeyI:'X',KeyU:'Y',KeyQ:'L1',KeyE:'R1',Enter:'START',ShiftRight:'SELECT',ShiftLeft:'SELECT'};")
        sb.appendLine("window.addEventListener('keydown',function(e){var k=kb[e.code];if(k&&!e.repeat){e.preventDefault();setKey(k,true);}});")
        sb.appendLine("window.addEventListener('keyup',function(e){var k=kb[e.code];if(k){e.preventDefault();setKey(k,false);}});")
        sb.appendLine("document.addEventListener('visibilitychange',function(){if(document.hidden){sendRaw('REL');}});")
        sb.appendLine("</script></body></html>")
        return sb.toString()
    }
}
// END CoopWebServer
