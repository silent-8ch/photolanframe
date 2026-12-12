package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.HostServer
import dd.p4u1.photowall.core.Protocol
import dd.p4u1.photowall.core.StreamInfo
import dd.p4u1.photowall.core.StreamProtocol
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.system.exitProcess

/**
 * Runs the Photo Wall host on this computer: the same host code as the Android app, with a
 * desktop image processor and the service advertised through macOS `dns-sd`.
 *
 * Usage: photowall-host [--data <dir>] [--control-port N] [--image-port N] [--stream-port N]
 *                       [--web-port N] [--no-web] [--no-mdns] [--no-stream] [--no-audio]
 */
object DesktopHost {
    @JvmStatic
    fun main(args: Array<String>) {
        var dataDir = File("host-data")
        var controlPort = Protocol.CONTROL_PORT
        var imagePort = Protocol.IMAGE_PORT
        var mdns = true
        var streaming = true
        var audio = true
        var streamPort = StreamProtocol.PORT
        var encoder = "videotoolbox"
        var webPort = WebFrameProtocol.PORT
        var web = true
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--data" -> dataDir = File(args.getOrNull(++i) ?: usage())
                "--control-port" -> controlPort = args.getOrNull(++i)?.toIntOrNull() ?: usage()
                "--image-port" -> imagePort = args.getOrNull(++i)?.toIntOrNull() ?: usage()
                "--no-mdns" -> mdns = false
                "--no-stream" -> streaming = false
                "--no-audio" -> audio = false
                "--encoder" -> encoder = args.getOrNull(++i)?.takeIf { it == "x264" || it == "videotoolbox" } ?: usage()
                "--stream-port" -> streamPort = args.getOrNull(++i)?.toIntOrNull() ?: usage()
                "--web-port" -> webPort = args.getOrNull(++i)?.toIntOrNull() ?: usage()
                "--no-web" -> web = false
                else -> usage()
            }
            i++
        }
        dataDir = dataDir.absoluteFile
        val tools = Tools(audio = audio)
        if (streaming && !tools.haveFfmpeg) {
            System.err.println("ffmpeg not found at ${tools.ffmpeg}: streaming and videos are off, devices render locally.")
            streaming = false
        }
        val screens = if (streaming) DesktopScreens(tools, dataDir.also { it.mkdirs() }) else null
        val scene = Scene(tools, screens)
        // the info pages are drawn into the streams, so they need streaming too
        val info = if (streaming) InfoPages(log = { println(it) }) else null
        val server = HostServer(
            dataDir, DesktopImageProcessor(), controlPort, imagePort, log = { println(it) },
            stream = if (streaming) StreamInfo(streamPort, StreamProtocol.FPS) else null,
            eventListener = if (streaming) { line -> scene.onEvent(line) } else null,
            videoHandler = if (streaming && tools.haveFfprobe) DesktopVideoHandler(tools) else null,
            audioControls = true,
            audioForcedOff = !audio,
            screenSupport = screens,
            infoSupport = info,
            macLookup = ArpTable()::mac
        )
        scene.server = server
        scene.info = info
        info?.bind(server)
        screens?.host = server
        var streamServer: StreamServer? = null
        var webServer: WebFrameServer? = null
        try {
            server.start()
            if (streaming) streamServer = StreamServer(server, scene, tools, streamPort, StreamProtocol.FPS, encoder).also {
                it.start()
                server.streamNumbers = it::numbers
            }
            info?.start()
            // the web frame shows what the host renders, so it needs streaming (ffmpeg) too
            if (streaming && web) webServer = WebFrameServer(scene, server.controlPort, webPort, streamPort).also { it.start() }
        } catch (e: Exception) {
            System.err.println("Could not start the host (is another one running, or a port in use?): ${e.message}")
            exitProcess(1)
        }
        var advert: Process? = null
        Runtime.getRuntime().addShutdownHook(Thread {
            advert?.destroy()
            streamServer?.stop()
            webServer?.stop()
            info?.close()
            scene.close()
            server.stop()
            killChildren()
            println("Photo Wall host stopped.")
        })
        if (mdns) advert = advertise(server.controlPort)

        val snap = server.snapshot()
        println("Photo Wall host running.")
        for (ip in lanAddresses()) println("  LAN address : $ip")
        println("  control port: ${server.controlPort}   image port: ${server.imagePort}   stream port: " +
            (if (streaming) "$streamPort (${StreamProtocol.FPS} fps)" else "off"))
        println("  web frame   : " + if (webServer != null) lanAddresses().joinToString("  ") { "http://$it:$webPort/" }.ifEmpty { "port $webPort" } else "off")
        if (webServer != null) println("  PC frame    : " + lanAddresses().joinToString("  ") { "http://$it:$webPort${PcFrame.PATH}" }.ifEmpty { "port $webPort${PcFrame.PATH}" })
        println("  mDNS        : " + if (advert != null) "\"${Protocol.SERVICE_NAME}\" _photowall._tcp" else "not advertised")
        println("  state in    : $dataDir  (${snap.devices.size} devices, image ${snap.image?.rev ?: "none"})")
        println("Press Ctrl-C to stop.")
        while (true) Thread.sleep(60_000)
    }

    /**
     * Kills every process this one started that is still running (ffmpeg captures, players, dns-sd),
     * so that stopping the host does not leave them holding a screen or the speakers.
     */
    fun killChildren(of: ProcessHandle = ProcessHandle.current()) {
        val all = try { of.descendants().toList() } catch (e: Exception) { return }
        for (p in all) {
            try { p.destroyForcibly() } catch (e: Exception) { }
        }
    }

    private fun usage(): Nothing {
        System.err.println("usage: photowall-host [--data <dir>] [--control-port N] [--image-port N] [--stream-port N]\n" +
            "                      [--web-port N] [--no-web] [--no-mdns] [--no-stream] [--no-audio]\n" +
            "                      [--encoder videotoolbox|x264]")
        exitProcess(2)
    }

    /** Registers the service with the system mDNS responder for as long as the child process lives. */
    private fun advertise(port: Int): Process? = try {
        ProcessBuilder("dns-sd", "-R", Protocol.SERVICE_NAME, "_photowall._tcp", "local", port.toString())
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
    } catch (e: Exception) {
        System.err.println("mDNS advertising unavailable (dns-sd: ${e.message}); frames need the host IP set manually.")
        null
    }

    private fun lanAddresses(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filter { it is Inet4Address && !it.isLoopbackAddress }
            .mapNotNull { it.hostAddress }
            .toList()
    } catch (e: Exception) {
        emptyList()
    }
}
