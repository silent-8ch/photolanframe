package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Fx
import dd.p4u1.photowall.core.Geometry
import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.ImageInfo
import dd.p4u1.photowall.core.Placement
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.RectD
import dd.p4u1.photowall.core.RippleSet
import dd.p4u1.photowall.core.SenseLocator
import dd.p4u1.photowall.core.SenseReport
import dd.p4u1.photowall.core.Vec3
import dd.p4u1.photowall.core.StreamProtocol
import dd.p4u1.photowall.core.WallState

/**
 * What every device renderer draws from: the host's state, the current (and outgoing) picture, the
 * eased view and the live ripples. Shared by all render threads.
 */
class Scene(private val tools: Tools, private val screens: DesktopScreens? = null) {
    class Shot(val state: WallState, val bounds: RectD?)

    lateinit var server: HostServer
    @Volatile var shot: Shot? = null
        private set
    @Volatile var current: Pic? = null
        private set
    @Volatile var previous: Pic? = null
        private set
    @Volatile var transitionStartMs = 0.0
        private set

    private var lastRefreshNs = 0L
    private var loadingRev = -1L
    private var loadSeq = 0

    private var easeAt = 0.0
    private var zoom = 1.0
    private var cx = 0.5
    private var cy = 0.5
    private var easeInit = false

    private val ripples = RippleSet()

    /** Re-reads the host state (at most every few ms) and reacts to a new picture. */
    fun refresh() {
        synchronized(this) {
            val now = System.nanoTime()
            if (shot != null && now - lastRefreshNs < 4_000_000L) return
            lastRefreshNs = now
            val st = server.snapshot()
            val old = shot
            shot = if (old != null && old.state == st) old else Shot(st, Geometry.worldBounds(st.devices))
            (current as? VideoPic)?.setAudio(st.audio)
            screens?.apply(st.screen)
            val img = st.image
            if (img == null) {
                if (current != null || previous != null) {
                    current?.close(); previous?.close()
                    current = null; previous = null
                }
                loadingRev = -1
            } else if (img.rev == loadingRev) {
                // same picture with a shifted image.at (seekVideo): no reload, no transition
                val cur = current
                if (cur != null && cur.info.rev == img.rev && cur.info.at != img.at) {
                    if (cur is VideoPic) cur.reseek(img, System.currentTimeMillis().toDouble() + StreamProtocol.LEAD_MS)
                    else cur.info = img
                }
            } else {
                loadingRev = img.rev
                val seq = ++loadSeq
                HostServer.daemon("pw-scene-load") { load(img, seq) }
            }
            // the outgoing picture is only kept for the transition
            val prev = previous
            if (prev != null && System.currentTimeMillis() > transitionStartMs + Fx.TRANSITION_MS + 1000) {
                prev.close()
                previous = null
            }
        }
    }

    private fun load(img: ImageInfo, seq: Int) {
        val now = System.currentTimeMillis().toDouble()
        val pic: Pic? = try {
            when {
                img.isVideo -> VideoPic(img, server.videoFileFor(img), tools, now + StreamProtocol.LEAD_MS)
                img.isGif -> GifPic(img, server.imageFileFor(img))
                else -> StillPic(img, server.imageFileFor(img))
            }
        } catch (e: Throwable) {
            println("could not load picture ${img.rev} for streaming: $e")
            // a video that cannot be decoded still has its poster
            try {
                if (img.isVideo) StillPic(img, server.imageFileFor(img)) else null
            } catch (e2: Throwable) {
                null
            }
        }
        synchronized(this) {
            if (seq != loadSeq || pic == null) {
                pic?.close()
                return
            }
            previous?.close()
            previous = current
            (previous as? VideoPic)?.close() // stop decoding and sound; its last frame stays in the ring
            current = pic
            (pic as? VideoPic)?.setAudio(shot?.state?.audio ?: server.snapshot().audio)
            // start = image.at, or the moment the picture finished loading if that is later
            transitionStartMs = maxOf(img.at.toDouble(), System.currentTimeMillis().toDouble() + StreamProtocol.LEAD_MS)
        }
    }

    /** The newest captured screen frame while screen sharing is on, else null. */
    fun screenFrame(): Frame? = if (shot?.state?.screen?.active == true) screens?.frame() else null

    /** The eased view at wall time [wallMs], written to [out] as zoom, cx, cy. */
    fun view(wallMs: Double, out: DoubleArray) {
        synchronized(ripples) {
            val target = shot?.state?.view
            if (target != null) {
                if (!easeInit) {
                    easeInit = true
                    zoom = target.zoom; cx = target.cx; cy = target.cy
                    easeAt = wallMs
                } else if (wallMs > easeAt) {
                    val dt = ((wallMs - easeAt) / 1000.0).coerceAtMost(0.25)
                    easeAt = wallMs
                    zoom = Placement.ease(zoom, target.zoom, dt)
                    cx = Placement.ease(cx, target.cx, dt)
                    cy = Placement.ease(cy, target.cy, dt)
                }
            }
            out[0] = zoom; out[1] = cx; out[2] = cy
        }
    }

    // ---- the person in front of the wall, for the audience (guarded by `sense`)
    private val sense = HashMap<String, Pair<SenseReport, Long>>()
    private var personAt = 0.0
    private var px = 0.0
    private var py = 0.0
    private var pz = 1500.0
    private var presence = 0.0
    private var seen = false

    /** The host's `sense` listener: the latest report per device. */
    fun onSense(id: String, at: Long, report: SenseReport) {
        synchronized(sense) { sense[id] = report to at }
    }

    /**
     * The eased person position (world mm, z into the room) at wall time [wallMs] into [out] as
     * x, y, z, presence (0 nobody … 1 seen). Easing makes the faces' eyes glide instead of jitter.
     */
    fun person(wallMs: Double, out: DoubleArray) {
        val st = shot?.state
        val devices = st?.devices ?: emptyList()
        synchronized(sense) {
            if (wallMs > personAt) {
                val dt = if (personAt == 0.0) 0.0 else ((wallMs - personAt) / 1000.0).coerceAtMost(0.25)
                personAt = wallMs
                val fix = SenseLocator.locate(devices, sense, System.currentTimeMillis(), st?.calibration)
                if (fix != null) {
                    val p = fix.point
                    if (!seen) { px = p.x; py = p.y; pz = p.z } // jump to the first fix, then glide
                    val k = 1.0 - Math.exp(-dt / PERSON_EASE_S)
                    px += (p.x - px) * k; py += (p.y - py) * k; pz += (p.z - pz) * k
                    seen = true
                }
                val target = if (fix != null) 1.0 else 0.0
                presence += (target - presence) * (1.0 - Math.exp(-dt / PRESENCE_EASE_S))
                if (presence < 0.001 && fix == null) seen = false
            }
            out[0] = px; out[1] = py; out[2] = pz; out[3] = if (seen) presence else 0.0
        }
    }

    /**
     * The wall's "down" (unit, wall frame: x right, y down the wall, z out into the room) into [out];
     * `(0, 1, 0)` for an upright wall or when no device reports gravity (PROTOCOL.md, "Tilt and calibration").
     */
    fun down(out: DoubleArray) {
        val t = shot?.state?.tilt
        if (t == null) { out[0] = 0.0; out[1] = 1.0; out[2] = 0.0 } else { out[0] = t.x; out[1] = t.y; out[2] = t.z }
    }

    /** Called by the host for every event line it broadcasts. */
    fun onEvent(line: String) {
        val o = Protocol.parse(line) ?: return
        if (Protocol.type(o) != "ripple") return
        val x = Protocol.num(o, "x") ?: return
        val y = Protocol.num(o, "y") ?: return
        val at = Protocol.num(o, "at") ?: return
        synchronized(ripples) { ripples.add(x, y, at, System.currentTimeMillis().toDouble()) }
    }

    /** Copies the live ripples into [out] as x, y, at triples; returns how many. */
    fun ripples(wallMs: Double, out: DoubleArray): Int {
        synchronized(ripples) {
            ripples.prune(wallMs)
            val n = ripples.count
            for (i in 0 until n) {
                out[i * 3] = ripples.x(i); out[i * 3 + 1] = ripples.y(i); out[i * 3 + 2] = ripples.at(i)
            }
            return n
        }
    }

    companion object {
        /** Time constants (s) for the person's position and for faces turning to / away from them. */
        const val PERSON_EASE_S = 0.15
        const val PRESENCE_EASE_S = 0.4
    }

    fun close() {
        synchronized(this) {
            loadSeq++
            screens?.close()
            current?.close(); previous?.close()
            current = null; previous = null
        }
    }
}
