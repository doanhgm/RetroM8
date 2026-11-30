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

        val leftSh = when {
            isPs1 -> "<button class='sh' data-k='L2'>L2</button><button class='sh' data-k='L1'>L1</button>"
            isSnes || isGba -> "<button class='sh' data-k='L1'>L</button>"
            else -> ""
        }
        val rightSh = when {
            isPs1 -> "<button class='sh' data-k='R1'>R1</button><button class='sh' data-k='R2'>R2</button>"
            isSnes || isGba -> "<button class='sh' data-k='R1'>R</button>"
            else -> ""
        }

        val lblTop = if (isPs1) "△" else if (isNes || isGba) "TA" else "X"
        val lblLeft = if (isPs1) "□" else if (isNes || isGba) "TB" else "Y"
        val lblRight = if (isPs1) "○" else "A"
        val lblBottom = if (isPs1) "×" else "B"
        val keyTop = if (isNes || isGba) "TA" else "X"
        val keyLeft = if (isNes || isGba) "TB" else "Y"
        val badge = if (isGba) "XEM CHUNG (GBA)" else "TAY CẦM P2 • $system"

        val sb = StringBuilder(5120)
        sb.appendLine("<!DOCTYPE html><html lang='vi'><head><meta charset='utf-8'>")
        sb.appendLine("<meta name='viewport' content='width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no,viewport-fit=cover'>")
        sb.appendLine("<meta name='apple-mobile-web-app-capable' content='yes'>")
        sb.append("<title>RetroM8 2P - ").append(safeName).appendLine("</title><style>")
        sb.appendLine("*{box-sizing:border-box;-webkit-touch-callout:none;-webkit-user-select:none;user-select:none;touch-action:none}")
        sb.appendLine("html,body{margin:0;padding:0;width:100%;height:100%;overflow:hidden;background:#09090d;color:#fff;font-family:-apple-system,BlinkMacSystemFont,Segoe UI,Roboto,sans-serif}")
        sb.appendLine(".wrap{display:flex;width:100vw;height:100dvh;height:100vh;padding:env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left)}")
        sb.appendLine(".side{width:clamp(140px,24vw,240px);display:flex;flex-direction:column;justify-content:space-between;padding:8px 6px;gap:6px;flex-shrink:0}")
        sb.appendLine(".center{flex:1;min-width:0;display:flex;flex-direction:column;align-items:center;justify-content:center;position:relative;padding:4px}")
        sb.appendLine(".topbar{position:absolute;top:6px;left:6px;right:6px;display:flex;justify-content:space-between;align-items:center;font-size:11px;z-index:5;pointer-events:none}")
        sb.appendLine(".pill{background:rgba(20,20,28,.82);border:1px solid #353546;border-radius:99px;padding:3px 9px;display:flex;align-items:center;gap:6px;pointer-events:auto}")
        sb.appendLine(".dot{width:8px;height:8px;border-radius:50%;background:#ef4444;display:inline-block}.dot.ok{background:#22c55e}")
        sb.appendLine(".fsbtn{background:rgba(25,25,34,.85);color:#e2e2ee;border:1px solid #3c3c4e;border-radius:8px;padding:4px 9px;font-size:11px;font-weight:700;pointer-events:auto}")
        sb.appendLine("#screen{width:100%;height:100%;max-height:100%;object-fit:contain;background:#000;border-radius:6px;border:1px solid #22222c}")
        sb.appendLine(".row{display:flex;gap:5px;width:100%}")
        sb.appendLine(".sh,.meta{flex:1;height:clamp(28px,8.5vh,40px);background:#22222c;color:#fff;border:1.5px solid #444456;border-radius:10px;font-weight:700;font-size:clamp(10px,2.8vh,13px);display:flex;align-items:center;justify-content:center}")
        sb.appendLine(".meta{height:clamp(24px,7.2vh,34px);font-size:clamp(9.5px,2.4vh,12px);color:#d8d8e8}")
        sb.append(".sh.on,.meta.on,.arm.on{background:").append(accentHex).appendLine(";border-color:#fff;color:#fff}")
        sb.appendLine(".padzone{flex:1;display:flex;align-items:center;justify-content:center;min-height:0}")
        sb.appendLine(".dpad{position:relative;width:min(100%,38vh,168px);aspect-ratio:1/1}")
        sb.appendLine(".arm{position:absolute;background:#23232e;border:1.5px solid #454558;border-radius:10px;display:flex;align-items:center;justify-content:center;color:#9ea0b6;font-size:14px;font-weight:700;pointer-events:none}")
        sb.appendLine(".arm.u{top:0;left:33%;width:34%;height:38%}.arm.d{bottom:0;left:33%;width:34%;height:38%}")
        sb.appendLine(".arm.l{left:0;top:33%;width:38%;height:34%}.arm.r{right:0;top:33%;width:38%;height:34%}")
        sb.appendLine(".arm.c{left:33%;top:33%;width:34%;height:34%;border:none;border-radius:0;background:#23232e}")
        sb.appendLine(".abxy{position:relative;width:min(100%,40vh,172px);aspect-ratio:1/1}")
        sb.appendLine(".btn{position:absolute;width:38%;height:38%;border-radius:50%;border:2px solid rgba(255,255,255,.35);color:#fff;font-weight:800;font-size:clamp(13px,3.6vh,18px);display:flex;align-items:center;justify-content:center;background:#282836}")
        sb.appendLine(".btn.top{top:0;left:31%;background:#2d4a7a}.btn.left{left:0;top:31%;background:#3a6b48}")
        sb.appendLine(".btn.right{right:0;top:31%;background:#9e2a3b}.btn.bottom{bottom:0;left:31%;background:#9c6b1f}")
        sb.appendLine(".btn.on{filter:brightness(1.45);border-color:#fff;transform:scale(.94)}")
        sb.appendLine(".hint{position:fixed;inset:0;background:rgba(8,8,12,.94);z-index:20;display:none;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:24px;gap:12px}")
        sb.append(".hint button{background:").append(accentHex).appendLine(";color:#fff;border:none;border-radius:10px;padding:10px 18px;font-weight:700;font-size:14px}")
        sb.appendLine("@media (orientation:portrait){.hint.show{display:flex}}")
        sb.appendLine("</style></head><body>")
        sb.appendLine("<div id='rotHint' class='hint show'><div style='font-size:34px'>📱↻</div><div style='font-size:16px;font-weight:700'>Xoay ngang điện thoại để chơi P2</div><div style='font-size:13px;color:#b8b8c8'>Màn hình game realtime + tay cầm sẽ bung rộng đẹp hơn</div><button id='btnPortrait'>Vẫn chơi màn dọc</button></div>")
        sb.appendLine("<div class='wrap'><div class='side'>")
        sb.append("<div class='row'>").append(leftSh).appendLine("</div>")
        sb.appendLine("<div class='row'><button class='meta' data-k='SELECT'>SELECT</button></div>")
        sb.appendLine("<div class='padzone'><div id='dpad' class='dpad'><div id='du' class='arm u'>▲</div><div id='dd' class='arm d'>▼</div><div id='dl' class='arm l'>◀</div><div id='dr' class='arm r'>▶</div><div class='arm c'></div></div></div></div>")
        sb.appendLine("<div class='center'><div class='topbar'>")
        sb.append("<div class='pill'><span id='dot' class='dot'></span><span id='st'>").append(badge).appendLine("</span></div>")
        sb.appendLine("<button id='btnFs' class='fsbtn'>⛶ Toàn màn</button></div><img id='screen' src='/stream' alt='RetroM8'></div>")
        sb.appendLine("<div class='side'>")
        sb.append("<div class='row'>").append(rightSh).appendLine("</div>")
        sb.appendLine("<div class='row'><button class='meta' data-k='START'>START</button></div>")
        sb.appendLine("<div class='padzone'><div class='abxy'>")
        sb.append("<button class='btn top' data-k='").append(keyTop).append("'>").append(lblTop).appendLine("</button>")
        sb.append("<button class='btn left' data-k='").append(keyLeft).append("'>").append(lblLeft).appendLine("</button>")
        sb.append("<button class='btn right' data-k='A'>").append(lblRight).appendLine("</button>")
        sb.append("<button class='btn bottom' data-k='B'>").append(lblBottom).appendLine("</button>")
        sb.appendLine("</div></div></div></div><script>")
        sb.appendLine("var ws=null,dot=document.getElementById('dot'),st=document.getElementById('st');")
        sb.append("var baseLabel='").append(badge).appendLine("';")
        sb.appendLine("var turboTimers={TA:null,TB:null},turboState={TA:false,TB:false};")
        sb.appendLine("document.getElementById('btnPortrait').addEventListener('click',function(){document.getElementById('rotHint').classList.remove('show');});")
        sb.appendLine("document.getElementById('btnFs').addEventListener('click',function(){var el=document.documentElement;if(el.requestFullscreen){el.requestFullscreen();}else if(el.webkitRequestFullscreen){el.webkitRequestFullscreen();}});")
        sb.appendLine("function sendRaw(s){if(ws&&ws.readyState===1){ws.send(s);}}")
        sb.appendLine("function setKey(k,on){")
        sb.appendLine("  if(k==='TA'||k==='TB'){var t=(k==='TA')?'A':'B';")
        sb.appendLine("    if(on){if(!turboTimers[k]){turboState[k]=true;sendRaw('D:'+t);turboTimers[k]=setInterval(function(){turboState[k]=!turboState[k];sendRaw((turboState[k]?'D:':'U:')+t);},55);}}")
        sb.appendLine("    else{if(turboTimers[k]){clearInterval(turboTimers[k]);turboTimers[k]=null;}sendRaw('U:'+t);}return;}")
        sb.appendLine("  sendRaw((on?'D:':'U:')+k);}")
        sb.appendLine("function connectWs(){var p=(location.protocol==='https:')?'wss://':'ws://';ws=new WebSocket(p+location.host+'/ws');")
        sb.appendLine("  ws.onopen=function(){dot.classList.add('ok');st.textContent=baseLabel;};")
        sb.appendLine("  ws.onclose=function(){dot.classList.remove('ok');st.textContent='Đang kết nối lại...';setTimeout(connectWs,1200);};")
        sb.appendLine("  ws.onerror=function(){try{ws.close();}catch(e){}};}")
        sb.appendLine("connectWs();var img=document.getElementById('screen');img.onerror=function(){setTimeout(function(){img.src='/stream?t='+Date.now();},1200);};")
        sb.appendLine("var btns=document.querySelectorAll('[data-k]');for(var i=0;i<btns.length;i++){(function(el){var k=el.getAttribute('data-k'),ac=false;")
        sb.appendLine("  function dn(e){e.preventDefault();if(!ac){ac=true;el.classList.add('on');setKey(k,true);}}")
        sb.appendLine("  function up(e){e.preventDefault();if(ac){ac=false;el.classList.remove('on');setKey(k,false);}}")
        sb.appendLine("  el.addEventListener('pointerdown',function(e){try{el.setPointerCapture(e.pointerId);}catch(x){}dn(e);});")
        sb.appendLine("  el.addEventListener('pointerup',up);el.addEventListener('pointercancel',up);el.addEventListener('lostpointercapture',up);})(btns[i]);}")
        sb.appendLine("var dpad=document.getElementById('dpad'),dEls={UP:document.getElementById('du'),DOWN:document.getElementById('dd'),LEFT:document.getElementById('dl'),RIGHT:document.getElementById('dr')};")
        sb.appendLine("var curD={UP:false,DOWN:false,LEFT:false,RIGHT:false},dpId=null;")
        sb.appendLine("function applyD(nx){['UP','DOWN','LEFT','RIGHT'].forEach(function(d){if(curD[d]!==nx[d]){curD[d]=nx[d];if(nx[d])dEls[d].classList.add('on');else dEls[d].classList.remove('on');setKey(d,nx[d]);}});}")
        sb.appendLine("function updD(cx,cy){var r=dpad.getBoundingClientRect(),dx=cx-(r.left+r.width/2),dy=cy-(r.top+r.height/2),dist=Math.sqrt(dx*dx+dy*dy),nx={UP:false,DOWN:false,LEFT:false,RIGHT:false};")
        sb.appendLine("  if(dist>r.width*0.11){var a=Math.atan2(dy,dx)*180/Math.PI;if(a>=-157.5&&a<=-22.5)nx.UP=true;if(a>=22.5&&a<=157.5)nx.DOWN=true;if(a>=-67.5&&a<=67.5)nx.RIGHT=true;if(a>=112.5||a<=-112.5)nx.LEFT=true;}applyD(nx);}")
        sb.appendLine("dpad.addEventListener('pointerdown',function(e){e.preventDefault();dpId=e.pointerId;try{dpad.setPointerCapture(e.pointerId);}catch(x){}updD(e.clientX,e.clientY);});")
        sb.appendLine("dpad.addEventListener('pointermove',function(e){if(e.pointerId===dpId){e.preventDefault();updD(e.clientX,e.clientY);}});")
        sb.appendLine("function endD(e){if(e.pointerId===dpId){dpId=null;applyD({UP:false,DOWN:false,LEFT:false,RIGHT:false});}}")
        sb.appendLine("dpad.addEventListener('pointerup',endD);dpad.addEventListener('pointercancel',endD);dpad.addEventListener('lostpointercapture',endD);")
        sb.appendLine("var kb={ArrowUp:'UP',KeyW:'UP',ArrowDown:'DOWN',KeyS:'DOWN',ArrowLeft:'LEFT',KeyA:'LEFT',ArrowRight:'RIGHT',KeyD:'RIGHT',KeyK:'A',KeyZ:'A',KeyJ:'B',KeyX:'B',KeyI:'X',KeyU:'Y',KeyQ:'L1',KeyE:'R1',Enter:'START',ShiftRight:'SELECT',ShiftLeft:'SELECT'};")
        sb.appendLine("window.addEventListener('keydown',function(e){var k=kb[e.code];if(k&&!e.repeat){e.preventDefault();setKey(k,true);}});")
        sb.appendLine("window.addEventListener('keyup',function(e){var k=kb[e.code];if(k){e.preventDefault();setKey(k,false);}});")
        sb.appendLine("document.addEventListener('visibilitychange',function(){if(document.hidden){sendRaw('REL');}});")
        sb.appendLine("</script></body></html>")
        return sb.toString()
    }
}
// END CoopWebServer
