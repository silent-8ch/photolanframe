package dd.p4u1.photowall

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import dd.p4u1.photowall.core.ChimeSync
import dd.p4u1.photowall.core.Chimes
import dd.p4u1.photowall.core.ScheduledNote

/**
 * Plays this device's chime notes (PROTOCOL.md, "Chimes (v5)") on one streaming [AudioTrack] with
 * media usage, so the device's media volume applies. A writer thread keeps the stream filled (silence
 * when nothing sounds) and starts each note at the frame that will leave the speaker at the note's
 * time, from [AudioTrack.getTimestamp] (or a latency estimate until one is available). Overlapping
 * notes are mixed and clipped to ±1; notes that would start more than 200 ms late are skipped.
 * Each (hz, hour) sound is synthesized once and cached. The track runs from [play] until the last
 * note has ended (plus a short idle time) and is released then, or by [stop]. Thread-safe.
 */
class ChimePlayer(context: Context) {
    private class Pending(val hz: Double, val hour: Boolean, val atNanos: Long, val gain: Float)
    private class Waiting(val samples: FloatArray, val gain: Float, val atNanos: Long)
    private class Voice(val samples: FloatArray, val gain: Float, val startFrame: Long)

    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val lock = Object()
    private val pending = ArrayList<Pending>()
    private var thread: Thread? = null
    /** Bumped by [stop]: a running thread with an older value exits. */
    private var token = 0
    /** Synthesized sounds by (hz, hour); only touched by the playback thread. */
    private val sounds = HashMap<Pair<Double, Boolean>, FloatArray>()

    /** Plays [notes] (delays relative to now, from the wall-time offset) at [volume] 0–1. */
    fun play(notes: List<ScheduledNote>, volume: Double) {
        if (notes.isEmpty()) return
        val now = System.nanoTime()
        val gain = volume.coerceIn(0.0, 1.0).toFloat()
        synchronized(lock) {
            for (n in notes) pending.add(Pending(n.hz, n.hour, ChimeSync.wallToNanos(n.delayMs, 0.0, now), gain))
            ensureThreadLocked()
            lock.notifyAll()
        }
    }

    /** Stops whatever is playing and releases the audio track; a later [play] starts again. */
    fun stop() {
        synchronized(lock) {
            pending.clear()
            token++
            lock.notifyAll()
        }
    }

    private fun ensureThreadLocked() {
        if (thread != null) return
        val myToken = token
        thread = Thread({ run(myToken) }, "pw-chime").also {
            it.isDaemon = true
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }
    }

    private fun sound(hz: Double, hour: Boolean): FloatArray {
        val key = Pair(hz, hour)
        sounds[key]?.let { return it }
        if (sounds.size >= MAX_CACHED) sounds.clear() // a host sending ever-new pitches can't grow it without bound
        return Chimes.synth(hz, hour).also { sounds[key] = it }
    }

    private fun latencyEstimateNanos(): Long = try {
        ChimeSync.fallbackLatencyNanos(
            audio?.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER),
            audio?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        )
    } catch (e: Exception) {
        ChimeSync.DEFAULT_LATENCY_NS
    }

    private fun run(myToken: Int) {
        var track: AudioTrack? = null
        try {
            val sr = Chimes.SAMPLE_RATE
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufBytes = maxOf(minBuf, BLOCK * 2 * 4)
            val t = if (Build.VERSION.SDK_INT >= 21) {
                AudioTrack(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                    AudioFormat.Builder()
                        .setSampleRate(sr)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                    bufBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE
                )
            } else {
                // Android 4.4: the stream-type constructor (the builders are API 21)
                @Suppress("DEPRECATION")
                AudioTrack(
                    AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufBytes, AudioTrack.MODE_STREAM
                )
            }
            track = t
            if (t.state != AudioTrack.STATE_INITIALIZED) throw IllegalStateException("AudioTrack not initialized")
            t.play()
            val latencyNs = latencyEstimateNanos()
            val maxLate = ChimeSync.msToFrames(Chimes.MAX_LATE_MS, sr)
            val ts = AudioTimestamp()
            var haveTs = false
            var tsFrame = 0L
            var tsNanos = 0L
            var nextTsBlock = 0L
            var blocks = 0L
            val waiting = ArrayList<Waiting>()
            val voices = ArrayList<Voice>()
            val mix = FloatArray(BLOCK)
            val out = ShortArray(BLOCK)
            var written = 0L
            var idleSince = System.nanoTime()
            while (true) {
                val taken: List<Pending> = synchronized(lock) {
                    if (token != myToken) return
                    if (pending.isEmpty() && waiting.isEmpty() && voices.isEmpty() &&
                        System.nanoTime() - idleSince > IDLE_RELEASE_NS
                    ) return
                    ArrayList(pending).also { pending.clear() }
                }
                for (p in taken) waiting.add(Waiting(sound(p.hz, p.hour), p.gain, p.atNanos))

                if (blocks >= nextTsBlock) {
                    if (t.getTimestamp(ts) && ts.framePosition > 0) {
                        haveTs = true
                        tsFrame = ts.framePosition
                        tsNanos = ts.nanoTime
                        nextTsBlock = blocks + TS_REFRESH_BLOCKS
                    } else {
                        nextTsBlock = blocks + TS_RETRY_BLOCKS
                    }
                }

                if (waiting.isNotEmpty()) {
                    val now = System.nanoTime()
                    val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    val iter = waiting.iterator()
                    while (iter.hasNext()) {
                        val w = iter.next()
                        val target = if (haveTs) ChimeSync.frameAt(w.atNanos, tsFrame, tsNanos, sr)
                        else ChimeSync.estimatedFrameAt(w.atNanos, now, head, latencyNs, sr)
                        when (val p = ChimeSync.place(target, written, BLOCK, maxLate)) {
                            ChimeSync.Placement.Later -> {}
                            ChimeSync.Placement.Skip -> iter.remove()
                            is ChimeSync.Placement.StartAt -> {
                                voices.add(Voice(w.samples, w.gain, p.frame))
                                iter.remove()
                            }
                        }
                    }
                }

                java.util.Arrays.fill(mix, 0f)
                for (v in voices) {
                    val from = maxOf(written, v.startFrame)
                    val to = minOf(written + BLOCK, v.startFrame + v.samples.size)
                    var f = from
                    while (f < to) {
                        mix[(f - written).toInt()] += v.samples[(f - v.startFrame).toInt()] * v.gain
                        f++
                    }
                }
                Chimes.toPcm16(mix, out)
                var off = 0
                while (off < BLOCK) {
                    val n = t.write(out, off, BLOCK - off) // blocks while the buffer is full: paces the loop
                    if (n <= 0) throw IllegalStateException("AudioTrack write failed: $n")
                    off += n
                }
                written += BLOCK
                blocks++
                voices.removeAll { it.startFrame + it.samples.size <= written }
                if (voices.isNotEmpty() || waiting.isNotEmpty()) idleSince = System.nanoTime()
            }
        } catch (e: Exception) {
            Log.w(TAG, "chime playback failed: $e")
            synchronized(lock) { pending.clear() } // no retry loop on a broken audio device
        } finally {
            try {
                track?.stop()
            } catch (e: Exception) {
            }
            track?.release()
            synchronized(lock) {
                thread = null
                // notes queued after this thread decided to exit (or after a stop) get a fresh one
                if (pending.isNotEmpty()) ensureThreadLocked()
            }
        }
    }

    companion object {
        private const val TAG = "PhotoWall"
        /** 10 ms of audio per mixing step. */
        private const val BLOCK = 441
        /** The track is released after this long without anything to play. */
        private const val IDLE_RELEASE_NS = 1_000_000_000L
        /** Timestamp refresh interval once one is available (blocks: 1 s). */
        private const val TS_REFRESH_BLOCKS = 100L
        /** Timestamp retry interval until one is available (blocks: 50 ms). */
        private const val TS_RETRY_BLOCKS = 5L
        /** Cached sounds kept at most (the tune and the hour chord use 16 distinct ones). */
        private const val MAX_CACHED = 32
    }
}
