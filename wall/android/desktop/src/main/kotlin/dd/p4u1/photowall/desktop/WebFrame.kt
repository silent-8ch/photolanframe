package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Hello
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.Mode
import dd.p4u1.photowall.core.NetAddr
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.Rotation
import dd.p4u1.photowall.core.StreamPacketReader
import dd.p4u1.photowall.core.StreamProtocol
import dd.p4u1.photowall.core.StreamQuality
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * Pure parts of the web frame: request parsing, validation and the page. A web frame is a browser
 * too old for the apps (a first-generation iPad on iOS 5) that shows its slice of the wall as JPEGs
 * the desktop host renders, fetched one after another.
 */
object WebFrameProtocol {
    const val PORT = 47804
    const val PLATFORM = "web"
    /** A session not heard from for this long is closed and its device goes offline. */
    const val IDLE_MS = 10_000L
    const val PING_MS = 5_000L
    const val MAX_SESSIONS = 8
    const val MAX_REQUEST_BYTES = 8 * 1024
    const val JPEG_QUALITY = 0.75f
    /** The page asks for at most this many frames per second. */
    const val MAX_FPS = 10
    /** CSS pixels per inch of full-size iPads (the gen 1 iPad has 132 ppi at device pixel ratio 1). */
    const val CSS_PPI = 132.0
    /** CSS pixels per inch of an iPad mini at device pixel ratio 1 (163 ppi), chosen by opening the page with `?mini`. */
    const val MINI_CSS_PPI = 163.0
    /** Swipe: at least this far within [SWIPE_MS], mostly sideways (PROTOCOL.md, "Gestures in photo mode"). */
    const val SWIPE_MM = 15.0
    const val SWIPE_MS = 600
    /** The page starts over (and reloads itself once the host answers) when no frame has arrived for this long. */
    const val STALL_MS = 15_000
    /** The page gives up on a request to the host that has not answered after this long. */
    const val REQUEST_MS = 8_000
    /** A 1x1 GIF the page puts in the image it just hid, so the browser lets go of the old frame. */
    const val BLANK = "data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7"

    private val ID = Regex("^[A-Za-z0-9-]{1,${Protocol.MAX_ID_LENGTH}}$")

    class Request(val method: String, val path: String, val query: Map<String, String>)

    /** The request line `GET /path?a=b HTTP/1.1` -> its parts, or null if it is not one. */
    fun parseRequestLine(line: String): Request? {
        val parts = line.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/")) return null
        val target = parts[1]
        if (!target.startsWith("/")) return null
        val q = target.indexOf('?')
        val path = if (q < 0) target else target.substring(0, q)
        return Request(parts[0], path, if (q < 0) emptyMap() else parseQuery(target.substring(q + 1)))
    }

    fun parseQuery(s: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (pair in s.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = decode(if (eq < 0) pair else pair.substring(0, eq)) ?: continue
            val v = decode(if (eq < 0) "" else pair.substring(eq + 1)) ?: continue
            if (k !in out) out[k] = v
        }
        return out
    }

    private fun decode(s: String): String? = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (e: Exception) {
        null
    }

    fun validId(id: String?): String? = id?.takeIf { ID.matches(it) }

    /** The hello a web frame sends, from `/hello?id=&name=&w=&h=&wmm=&hmm=`; null if anything is missing or out of range. */
    fun hello(q: Map<String, String>): Hello? {
        val id = validId(q["id"]) ?: return null
        val w = q["w"]?.toIntOrNull() ?: return null
        val h = q["h"]?.toIntOrNull() ?: return null
        val wmm = q["wmm"]?.toDoubleOrNull() ?: return null
        val hmm = q["hmm"]?.toDoubleOrNull() ?: return null
        if (w !in 16..8192 || h !in 16..8192) return null
        if (!wmm.isFinite() || !hmm.isFinite() || wmm !in 10.0..5000.0 || hmm !in 10.0..5000.0) return null
        val name = Protocol.cleanText(q["name"] ?: "", Protocol.MAX_NAME_LENGTH).ifEmpty { "Web frame" }
        return Hello(id, name, PLATFORM, w, h, wmm, hmm)
    }

    /** `nav` direction from `/nav?dir=`: 1 (next) or -1 (previous). */
    fun navDir(q: Map<String, String>): Int? = q["dir"]?.toIntOrNull()?.takeIf { it == 1 || it == -1 }

    /**
     * A browser cannot be turned, so its page always reports the screen as it lies in the browser.
     * The hello the host gets is for the screen as mounted: width and height swap at 90/270.
     */
    fun mounted(h: Hello, rotation: Int): Hello =
        if (Rotation.isLandscape(rotation)) h.copy(widthPx = h.heightPx, heightPx = h.widthPx, widthMm = h.heightMm, heightMm = h.widthMm)
        else h

    /**
     * The `nav` a swipe means on a device mounted at [rotation]. The page reports the swipe in its own
     * axes (`axis` x or y, `dir` 1 for toward its left or top); null when the swipe is not sideways
     * as the viewer sees it.
     */
    fun navDir(q: Map<String, String>, rotation: Int): Int? {
        val dir = navDir(q) ?: return null
        val axis = q["axis"] ?: "x"
        return when (rotation) {
            90 -> if (axis == "y") -dir else null
            180 -> if (axis == "x") -dir else null
            270 -> if (axis == "y") dir else null
            else -> if (axis == "x") dir else null
        }
    }

    /** The page. Plain ES3 JavaScript: Safari on iOS 5 has no let, arrow functions or fetch. */
    val page: String = """
<!DOCTYPE html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black">
<title>Photo Wall</title>
<style>
html,body{margin:0;padding:0;background:#000;overflow:hidden;width:100%;height:100%}
img{position:absolute;left:0;top:0;width:100%;height:100%;display:block;border:0}
#msg{position:absolute;left:0;right:0;bottom:10px;color:#777;font:14px Helvetica,Arial,sans-serif;text-align:center}
</style></head>
<body><img id="a" alt=""><img id="b" alt="" style="visibility:hidden"><div id="msg">Connecting…</div>
<script>
(function () {
  var MINI = /(^|[?&])mini(=|&|${'$'})/.test(window.location.search.replace(/^\?/, '&'));
  var MIN_MS = ${1000 / MAX_FPS}, PX_PER_MM = (MINI ? $MINI_CSS_PPI : $CSS_PPI) / 25.4, SWIPE_PX = $SWIPE_MM * PX_PER_MM, SWIPE_MS = $SWIPE_MS;
  var id = null;
  try { id = window.localStorage.getItem('photowallWebId'); } catch (e) {}
  if (!id || !/^[A-Za-z0-9-]{1,64}${'$'}/.test(id)) {
    id = 'web-';
    for (var i = 0; i < 24; i++) id += '0123456789abcdef'.charAt(Math.floor(Math.random() * 16));
    try { window.localStorage.setItem('photowallWebId', id); } catch (e) {}
  }
  var imgs = [document.getElementById('a'), document.getElementById('b')], shown = 0;
  var msg = document.getElementById('msg');
  var ready = false, loading = false, sizeKey = '', helloTimer = null;
  var STALL_MS = $STALL_MS, REQUEST_MS = $REQUEST_MS, BLANK = '$BLANK';
  var gen = 0, progress = new Date().getTime(), stalled = false;

  function get(url, done) {
    var x = new XMLHttpRequest(), over = false;
    function finish(status) {
      if (over) return;
      over = true;
      clearTimeout(timer);
      if (done) done(status);
    }
    var timer = setTimeout(function () { finish(0); try { x.abort(); } catch (e) {} }, REQUEST_MS);
    x.onreadystatechange = function () { if (x.readyState === 4) finish(x.status); };
    x.open('GET', url, true);
    x.send(null);
  }
  function hello() {
    if (helloTimer) { clearTimeout(helloTimer); helloTimer = null; }
    var dpr = window.devicePixelRatio || 1, w = window.innerWidth, h = window.innerHeight;
    sizeKey = w + 'x' + h;
    get('/hello?id=' + id + '&name=' + encodeURIComponent(MINI ? 'iPad mini (web)' : 'iPad (web)') +
        '&w=' + Math.round(w * dpr) + '&h=' + Math.round(h * dpr) +
        '&wmm=' + (w / PX_PER_MM).toFixed(1) + '&hmm=' + (h / PX_PER_MM).toFixed(1) + '&t=' + new Date().getTime(),
      function (status) {
        if (status === 200) {
          // a stalled page starts fresh, but only now the host has answered: a reload it cannot reach would strand the page
          if (stalled) { window.location.reload(); return; }
          progress = new Date().getTime();
          ready = true;
          msg.style.display = 'none';
          next(0);
        } else {
          ready = false;
          msg.style.display = 'block';
          msg.innerHTML = 'Cannot reach the wall host. Retrying…';
          helloTimer = setTimeout(hello, 2000);
        }
      });
  }
  function next(delay) {
    if (loading || !ready) return;
    loading = true;
    setTimeout(function () {
      var started = new Date().getTime(), back = imgs[1 - shown], front = imgs[shown], g = ++gen;
      back.onload = function () {
        // not this request's frame: an abandoned one, or the blank put in when this image was hidden
        if (g !== gen || !(back.naturalWidth > 1)) return;
        back.style.visibility = 'visible';
        front.style.visibility = 'hidden';
        // Safari on iOS 5 keeps every frame it has loaded until the image holds something else
        front.onload = front.onerror = null;
        front.src = BLANK;
        shown = 1 - shown;
        loading = false;
        progress = new Date().getTime();
        next(Math.max(0, MIN_MS - (progress - started)));
      };
      back.onerror = function () {
        if (g !== gen) return;
        loading = false;
        ready = false;
        hello();
      };
      back.src = '/frame.jpg?id=' + id + '&t=' + started;
    }, delay);
  }
  // a frame that never arrives (and never fails) would leave the page on its last picture for good
  setInterval(function () {
    if (new Date().getTime() - progress < STALL_MS) return;
    progress = new Date().getTime();
    gen++;
    stalled = true;
    loading = false;
    ready = false;
    hello();
  }, 5000);
  function resized() {
    if (window.innerWidth + 'x' + window.innerHeight !== sizeKey) hello();
  }
  window.addEventListener('resize', resized, false);
  window.addEventListener('orientationchange', function () { setTimeout(resized, 300); }, false);

  var sx = 0, sy = 0, st = 0, tracking = false;
  document.addEventListener('touchstart', function (e) {
    tracking = e.touches.length === 1;
    if (tracking) { sx = e.touches[0].pageX; sy = e.touches[0].pageY; st = new Date().getTime(); }
  }, false);
  document.addEventListener('touchmove', function (e) { e.preventDefault(); }, false);
  document.addEventListener('touchend', function (e) {
    if (!tracking || e.changedTouches.length < 1) return;
    tracking = false;
    var dx = e.changedTouches[0].pageX - sx, dy = e.changedTouches[0].pageY - sy;
    if (new Date().getTime() - st > SWIPE_MS) return;
    // the host knows how the device is mounted: it decides which axis is sideways
    if (Math.abs(dx) >= SWIPE_PX && Math.abs(dx) > 2 * Math.abs(dy)) {
      get('/nav?id=' + id + '&axis=x&dir=' + (dx < 0 ? 1 : -1) + '&t=' + new Date().getTime(), null);
    } else if (Math.abs(dy) >= SWIPE_PX && Math.abs(dy) > 2 * Math.abs(dx)) {
      get('/nav?id=' + id + '&axis=y&dir=' + (dy < 0 ? 1 : -1) + '&t=' + new Date().getTime(), null);
    }
  }, false);

  hello();
})();
</script></body></html>
""".trimStart()
}

/**
 * The web frame server (port 47804): serves [WebFrameProtocol.page], registers each browser as a
 * device over its own control connection to this host, and renders that device's slice as a JPEG
 * per request. A browser that stops asking is dropped after [WebFrameProtocol.IDLE_MS].
 */
class WebFrameServer(
    private val scene: Scene,
    private val controlPort: Int,
    private val port: Int = WebFrameProtocol.PORT,
    private val streamPort: Int = StreamProtocol.PORT,
    private val clock: () -> Long = System::currentTimeMillis
) {
    /** Sockets a request handed over to a PC frame bridge: they outlive the request. Guarded by itself. */
    private val bridges = HashSet<Socket>()
    private var socket: ServerSocket? = null
    private val sessions = HashMap<String, Session>()
    private var pool: ThreadPoolExecutor? = null
    @Volatile private var running = false

    val boundPort: Int get() = socket?.localPort ?: port

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port), 16)
        socket = s
        pool = ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS, SynchronousQueue(), HostServer.daemonFactory("pw-web-http"))
        running = true
        HostServer.daemon("pw-web-accept") {
            while (running) {
                val c = try { s.accept() } catch (e: Exception) { break }
                try {
                    c.soTimeout = 10_000
                    pool!!.execute {
                        try { serve(c) } catch (e: Exception) { } finally {
                            if (synchronized(bridges) { c !in bridges }) HostServer.closeQuietly(c)
                        }
                    }
                } catch (e: Exception) {
                    HostServer.closeQuietly(c) // all workers busy
                }
            }
        }
        HostServer.daemon("pw-web-keepalive") {
            while (running) {
                try { Thread.sleep(1_000) } catch (e: InterruptedException) { break }
                housekeeping()
            }
        }
    }

    fun stop() {
        running = false
        HostServer.closeQuietly(socket)
        pool?.shutdownNow()
        val all = synchronized(sessions) { ArrayList(sessions.values).also { sessions.clear() } }
        for (s in all) s.close()
        val open = synchronized(bridges) { ArrayList(bridges).also { bridges.clear() } }
        for (b in open) HostServer.closeQuietly(b)
    }

    fun bridgeCount(): Int = synchronized(bridges) { bridges.size }

    fun sessionCount(): Int = synchronized(sessions) { sessions.size }

    /** Closes idle sessions (their device goes offline) and pings the rest so the host keeps them. */
    fun housekeeping() {
        val now = clock()
        val all = synchronized(sessions) { ArrayList(sessions.values) }
        for (s in all) {
            if (now - s.lastSeen > WebFrameProtocol.IDLE_MS || !s.alive) {
                synchronized(sessions) { if (sessions[s.id] === s) sessions.remove(s.id) }
                s.close()
            } else if (now - s.lastPing >= WebFrameProtocol.PING_MS) {
                s.lastPing = now
                s.send(Protocol.ping())
            }
        }
    }

    private fun serve(c: Socket) {
        val input = c.getInputStream()
        val head = readHead(input) ?: return
        val req = WebFrameProtocol.parseRequestLine(head.lineSequence().first().trimEnd('\r')) ?: return
        val out = c.getOutputStream()
        if (req.method != "GET") return respond(out, 405, "text/plain", "GET only".toByteArray())
        when (req.path) {
            PcFrame.PATH -> respond(out, 200, "text/html; charset=utf-8", PcFrame.page.toByteArray(Charsets.UTF_8))
            PcFrame.CONTROL_PATH, PcFrame.STREAM_PATH -> bridge(c, req, head)
            "/", "/index.html" -> respond(out, 200, "text/html; charset=utf-8", WebFrameProtocol.page.toByteArray(Charsets.UTF_8))
            "/hello" -> {
                val h = WebFrameProtocol.hello(req.query) ?: return respond(out, 400, "text/plain", "bad hello".toByteArray())
                if (hello(h, c.inetAddress?.hostAddress)) respond(out, 200, "application/json", "{\"ok\":true}".toByteArray())
                else respond(out, 503, "text/plain", "host unavailable".toByteArray())
            }
            "/frame.jpg" -> {
                val id = WebFrameProtocol.validId(req.query["id"]) ?: return respond(out, 400, "text/plain", "bad id".toByteArray())
                val s = synchronized(sessions) { sessions[id] } ?: return respond(out, 404, "text/plain", "say hello first".toByteArray())
                s.lastSeen = clock()
                respond(out, 200, "image/jpeg", s.frame())
            }
            "/nav" -> {
                val id = WebFrameProtocol.validId(req.query["id"])
                val s = id?.let { synchronized(sessions) { sessions[it] } }
                if (s == null || WebFrameProtocol.navDir(req.query) == null) return respond(out, 400, "text/plain", "bad nav".toByteArray())
                s.lastSeen = clock()
                WebFrameProtocol.navDir(req.query, s.rotation())?.let { s.send(Protocol.nav(it)) }
                respond(out, 204, "text/plain", ByteArray(0))
            }
            else -> respond(out, 404, "text/plain", "not found".toByteArray())
        }
    }

    /** Registers (or re-registers, e.g. after rotation) a browser. False if the host cannot be reached or is full. */
    fun hello(h: Hello, addr: String? = null): Boolean {
        val existing = synchronized(sessions) { sessions[h.id] }
        if (existing != null && existing.alive) {
            existing.lastSeen = clock()
            existing.hello(h, addr)
            return true
        }
        val fresh: Session
        synchronized(sessions) {
            if (existing == null && sessions.size >= WebFrameProtocol.MAX_SESSIONS) return false
            fresh = Session(h.id)
            sessions[h.id] = fresh
        }
        existing?.close()
        if (!fresh.connect()) {
            synchronized(sessions) { if (sessions[h.id] === fresh) sessions.remove(h.id) }
            return false
        }
        fresh.hello(h, addr)
        return true
    }

    private inner class Session(val id: String) {
        @Volatile var lastSeen = clock()
        @Volatile var lastPing = clock()
        @Volatile var alive = false
        private var sock: Socket? = null
        private var out: OutputStream? = null
        private var renderer: DeviceRenderer? = null
        private var hello: Hello? = null

        fun connect(): Boolean = try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", controlPort), 3_000)
            s.tcpNoDelay = true
            sock = s
            out = s.getOutputStream()
            alive = true
            HostServer.daemon("pw-web-control") { drain(s.getInputStream()) }
            true
        } catch (e: Exception) {
            false
        }

        /** The host's messages are not needed (the picture comes from the scene); read them so the socket never backs up. */
        private fun drain(input: InputStream) {
            val buf = ByteArray(16 * 1024)
            try {
                while (input.read(buf) >= 0) { /* discard */ }
            } catch (e: Exception) {
                // closed
            }
            alive = false
        }

        /** This device's `rotation` in the host's latest state (0 until the host knows it). */
        fun rotation(): Int {
            scene.refresh()
            val r = scene.shot?.state?.device(id)?.rotation ?: 0
            return if (Rotation.isValid(r)) r else 0
        }

        fun hello(h: Hello, addr: String? = null) {
            synchronized(this) { hello = h }
            NetAddr.lan(addr)?.let { send(Protocol.via(it)) } // the host sees this bridge, not the browser
            send(Protocol.hello(WebFrameProtocol.mounted(h, rotation())))
        }

        fun send(line: String) {
            synchronized(this) {
                try {
                    out?.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out?.flush()
                } catch (e: Exception) {
                    alive = false
                }
            }
        }

        fun frame(): ByteArray = synchronized(this) {
            scene.refresh()
            val shot = scene.shot
            val h = hello
            val dev = shot?.state?.device(id)
            val turn = dev?.rotation?.takeIf { Rotation.isValid(it) } ?: 0
            val (w, ht) = StreamQuality.renderSize(dev?.widthPx ?: h?.widthPx ?: 640, dev?.heightPx ?: h?.heightPx ?: 480, 0)
            val image = when {
                shot == null || dev == null -> WebFrameImages.label(w, ht, "Connecting…", null)
                shot.state.mode != Mode.PHOTO -> WebFrameImages.label(w, ht, dev.name, "Arrange the wall from another frame")
                else -> {
                    val r = renderer?.takeIf { it.width == w && it.height == ht } ?: run {
                        renderer?.dispose()
                        DeviceRenderer(w, ht).also { renderer = it }
                    }
                    r.render(scene, shot, dev, clock().toDouble())
                    r.image
                }
            }
            // drawn upright for the device as mounted, then turned back into the browser's own axes
            WebFrameImages.jpeg(WebFrameImages.turned(image, turn))
        }

        fun close() {
            alive = false
            HostServer.closeQuietly(sock)
            synchronized(this) {
                renderer?.dispose()
                renderer = null
            }
        }
    }

    /**
     * Upgrades the request to a WebSocket and joins it to the host's control or stream port, so the
     * PC frame page can be a frame like any other. Only this server's own pages may ask: any other
     * website open in the same browser could otherwise drive the wall.
     */
    private fun bridge(c: Socket, req: WebFrameProtocol.Request, head: String) {
        val out = c.getOutputStream()
        val headers = WebSocket.headers(head)
        val key = WebSocket.key(headers) ?: return respond(out, 400, "text/plain", "WebSocket only".toByteArray())
        if (!PcBridge.sameOrigin(headers["origin"], headers["host"])) return respond(out, 403, "text/plain", "wrong origin".toByteArray())
        val stream = req.path == PcFrame.STREAM_PATH
        val id = if (stream) WebFrameProtocol.validId(req.query["id"]) ?: return respond(out, 400, "text/plain", "bad id".toByteArray()) else null
        val full = synchronized(bridges) { if (bridges.size >= PcFrame.MAX_BRIDGES) true else { bridges.add(c); false } }
        if (full) return respond(out, 503, "text/plain", "too many frames".toByteArray())
        val upstream = Socket()
        val done = { _: Unit ->
            HostServer.closeQuietly(upstream)
            HostServer.closeQuietly(c)
            synchronized(bridges) { bridges.remove(c) }
            Unit
        }
        try {
            upstream.connect(InetSocketAddress("127.0.0.1", if (stream) streamPort else controlPort), 3_000)
            upstream.tcpNoDelay = true
            c.tcpNoDelay = true
            c.soTimeout = PcFrame.SILENT_MS
            out.write(WebSocket.handshake(key))
            out.flush()
            if (!stream) NetAddr.lan(c.inetAddress?.hostAddress)?.let {
                upstream.getOutputStream().write((Protocol.via(it) + "\n").toByteArray(Charsets.UTF_8))
            }
        } catch (e: Exception) {
            done(Unit)
            return
        }
        val ws = WebSocket.Writer(out)
        val fromPage = WebSocket.Reader(c.getInputStream())
        HostServer.daemon(if (stream) "pw-pc-stream" else "pw-pc-control") {
            try {
                if (id != null) PcBridge.stream(id, upstream, ws) else PcBridge.control(upstream, ws)
            } catch (e: Exception) {
                // either end went away
            } finally {
                done(Unit)
            }
        }
        HostServer.daemon("pw-pc-in") {
            try {
                PcBridge.fromPage(fromPage, ws, upstream.getOutputStream(), statsOnly = stream)
            } catch (e: Exception) {
                // either end went away
            } finally {
                done(Unit)
            }
        }
    }

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var last4 = 0
        while (buf.size() < WebFrameProtocol.MAX_REQUEST_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0d0a0d0a || (last4 and 0xffff) == 0x0a0a) return String(buf.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) {
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; else -> "Service Unavailable"
        }
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }
}

/** The two directions of a PC frame bridge: plain loops over streams, so they can be tested without sockets. */
object PcBridge {
    /** True when the page that opened the WebSocket came from this very server. */
    fun sameOrigin(origin: String?, host: String?): Boolean {
        if (origin == null || host == null || host.isEmpty()) return false
        return origin == "http://$host"
    }

    /** Host control lines to the page, one text message each, until the host closes. */
    fun control(upstream: Socket, ws: WebSocket.Writer) {
        val lines = upstream.getInputStream().bufferedReader(Charsets.UTF_8)
        while (true) {
            val line = lines.readLine() ?: return
            if (line.isNotEmpty()) ws.text(line)
        }
    }

    /** Says `streamHello` for [id], passes on the `streamInfo` and then sends the video as fragmented MP4. */
    fun stream(id: String, upstream: Socket, ws: WebSocket.Writer) {
        upstream.getOutputStream().write((StreamProtocol.hello(id) + "\n").toByteArray(Charsets.UTF_8))
        upstream.getOutputStream().flush()
        val input = java.io.BufferedInputStream(upstream.getInputStream(), 64 * 1024)
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return // unknown id: the host closed
            if (b == '\n'.code) break
            if (line.size() > 1024) return
            line.write(b)
        }
        val text = String(line.toByteArray(), Charsets.UTF_8)
        val info = StreamProtocol.parseInfo(text) ?: return
        ws.text(text)
        val mux = Fmp4Stream(info[0], info[1], info[2])
        val packets = StreamPacketReader(input)
        while (true) {
            val pkt = packets.next() ?: return
            for (o in mux.push(pkt)) {
                when (o) {
                    is Fmp4Stream.Out.Text -> ws.text(o.json)
                    is Fmp4Stream.Out.Binary -> ws.binary(o.bytes)
                }
            }
        }
    }

    /**
     * The page's messages to the host, one line each. On a stream bridge the page may only send
     * `streamStats`. Returns when the page closes.
     */
    fun fromPage(reader: WebSocket.Reader, ws: WebSocket.Writer, upstream: OutputStream, statsOnly: Boolean) {
        while (true) {
            val m = reader.next() ?: return
            when (m.opcode) {
                WebSocket.CLOSE -> return
                WebSocket.PING -> ws.send(WebSocket.PONG, m.data)
                WebSocket.TEXT -> {
                    val line = m.text
                    if (line.isEmpty() || line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) continue
                    if (statsOnly && StreamQuality.parseStats(line) == null) continue
                    upstream.write((line + "\n").toByteArray(Charsets.UTF_8))
                    upstream.flush()
                }
            }
        }
    }
}

/** Images for the web frame: status labels and JPEG encoding. */
object WebFrameImages {
    fun label(w: Int, h: Int, title: String, note: String?): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = Color(17, 17, 17)
            g.fillRect(0, 0, w, h)
            g.color = Color(220, 220, 220)
            g.font = Font(Font.SANS_SERIF, Font.BOLD, maxOf(14, h / 14))
            var fm = g.fontMetrics
            g.drawString(title, (w - fm.stringWidth(title)) / 2, h / 2)
            if (note != null) {
                g.color = Color(140, 140, 140)
                g.font = Font(Font.SANS_SERIF, Font.PLAIN, maxOf(12, h / 28))
                fm = g.fontMetrics
                g.drawString(note, (w - fm.stringWidth(note)) / 2, h / 2 + fm.height * 2)
            }
        } finally {
            g.dispose()
        }
        return img
    }

    /**
     * [img], drawn upright for a device mounted at [rotation] (degrees clockwise from upright
     * portrait), as that device's browser must show it: turned the other way by the same amount.
     * Returns [img] itself at 0.
     */
    fun turned(img: BufferedImage, rotation: Int): BufferedImage {
        if (rotation != 90 && rotation != 180 && rotation != 270) return img
        val w = img.width
        val h = img.height
        val src = img.getRGB(0, 0, w, h, null, 0, w)
        val ow = if (rotation == 180) w else h
        val oh = if (rotation == 180) h else w
        val dst = IntArray(ow * oh)
        for (y in 0 until oh) {
            for (x in 0 until ow) {
                dst[y * ow + x] = when (rotation) {
                    90 -> src[x * w + (w - 1 - y)]        // a quarter turn counter-clockwise
                    180 -> src[(h - 1 - y) * w + (w - 1 - x)]
                    else -> src[(h - 1 - x) * w + y]      // a quarter turn clockwise
                }
            }
        }
        val out = BufferedImage(ow, oh, BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, ow, oh, dst, 0, ow)
        return out
    }

    fun jpeg(img: BufferedImage, quality: Float = WebFrameProtocol.JPEG_QUALITY): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val buf = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(buf).use { ios ->
                writer.output = ios
                val p = writer.defaultWriteParam
                p.compressionMode = ImageWriteParam.MODE_EXPLICIT
                p.compressionQuality = quality
                writer.write(null, IIOImage(img, null, null), p)
            }
        } finally {
            writer.dispose()
        }
        return buf.toByteArray()
    }
}
