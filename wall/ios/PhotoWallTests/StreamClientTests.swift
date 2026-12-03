import XCTest
import Network
@testable import PhotoWall

/// The stream channel end to end against a small in-process server.
final class StreamClientTests: XCTestCase {
    private final class Server {
        let listener: NWListener
        let queue = DispatchQueue(label: "test.stream.server")
        var onHello: ((String) -> Void)?
        var reply = Data()
        var connections: [NWConnection] = []
        var accepted = 0

        init() throws {
            listener = try NWListener(using: .tcp, on: .any)
        }

        func start() -> Int {
            let ready = DispatchSemaphore(value: 0)
            listener.stateUpdateHandler = { state in
                if case .ready = state { ready.signal() }
            }
            listener.newConnectionHandler = { [weak self] c in
                guard let self = self else { return }
                self.accepted += 1
                self.connections.append(c)
                c.start(queue: self.queue)
                c.receive(minimumIncompleteLength: 1, maximumLength: 4096) { data, _, _, _ in
                    self.onHello?(String(decoding: data ?? Data(), as: UTF8.self))
                    c.send(content: self.reply, completion: .contentProcessed { _ in })
                }
            }
            listener.start(queue: queue)
            _ = ready.wait(timeout: .now() + 5)
            return Int(listener.port?.rawValue ?? 0)
        }

        func closeAll() {
            queue.sync {
                connections.forEach { $0.cancel() }
                connections.removeAll()
            }
        }
    }

    private func packet(pts: Int64, flags: UInt8, payload: [UInt8]) -> Data {
        var d = Data()
        let n = UInt32(payload.count)
        d.append(contentsOf: [UInt8(n >> 24), UInt8(n >> 16 & 255), UInt8(n >> 8 & 255), UInt8(n & 255)])
        let p = UInt64(bitPattern: pts)
        for shift in stride(from: 56, through: 0, by: -8) { d.append(UInt8(p >> UInt64(shift) & 255)) }
        d.append(flags)
        d.append(contentsOf: payload)
        return d
    }

    func testConnectsSaysHelloAndDeliversInfoAndPackets() throws {
        let server = try Server()
        server.reply = Data("{\"type\":\"streamInfo\",\"width\":1136,\"height\":640,\"fps\":60}\n".utf8)
            + packet(pts: 1796155081788, flags: 1, payload: [0, 0, 0, 1, 0x65, 1, 2])
            + packet(pts: 1796155081805, flags: 0, payload: [0, 0, 1, 0x41, 3])
        let hello = expectation(description: "hello received")
        server.onHello = { line in
            XCTAssertTrue(line.contains("\"type\":\"streamHello\""), line)
            XCTAssertTrue(line.contains("\"id\":\"ipod-1\""), line)
            XCTAssertTrue(line.hasSuffix("\n"))
            hello.fulfill()
        }
        let port = server.start()
        XCTAssertGreaterThan(port, 0)

        let client = StreamClient()
        let opened = expectation(description: "opened")
        let info = expectation(description: "info")
        let packets = expectation(description: "two packets")
        packets.expectedFulfillmentCount = 2
        var received: [StreamPacket] = []
        client.onOpened = { opened.fulfill() }
        client.onInfo = { i in
            XCTAssertTrue(Thread.isMainThread)
            XCTAssertEqual(i, StreamInfo(width: 1136, height: 640, fps: 60))
            info.fulfill()
        }
        client.onPacket = { p in
            XCTAssertFalse(Thread.isMainThread, "packets are handled off the main thread")
            received.append(p)
            packets.fulfill()
        }
        client.start(host: "127.0.0.1", port: port, deviceId: "ipod-1")
        XCTAssertTrue(client.isStarted)
        wait(for: [hello, opened, info, packets], timeout: 5)
        XCTAssertEqual(received.map { $0.ptsMs }, [1796155081788, 1796155081805])
        XCTAssertEqual(received.map { $0.keyframe }, [true, false])
        XCTAssertTrue(client.isConnected)
        client.stop()
        XCTAssertFalse(client.isStarted)
        XCTAssertFalse(client.isConnected)
    }

    func testReconnectsAfterTheHostCloses() throws {
        let server = try Server()
        server.reply = Data("{\"type\":\"streamInfo\",\"width\":16,\"height\":16,\"fps\":60}\n".utf8)
        let port = server.start()
        let client = StreamClient()
        let first = expectation(description: "first info")
        let second = expectation(description: "info again after reconnect")
        let disconnected = expectation(description: "disconnect reported")
        var infos = 0
        client.onInfo = { _ in
            infos += 1
            if infos == 1 { first.fulfill() } else if infos == 2 { second.fulfill() }
        }
        var reported = false
        client.onDisconnect = {
            if !reported { reported = true; disconnected.fulfill() }
        }
        client.start(host: "127.0.0.1", port: port, deviceId: "x")
        wait(for: [first], timeout: 5)
        server.closeAll()
        wait(for: [disconnected, second], timeout: 8)
        XCTAssertGreaterThanOrEqual(server.accepted, 2)
        client.stop()
    }

    func testRestartOpensAFreshConnectionAndRepeatedStartIsIgnored() throws {
        let server = try Server()
        server.reply = Data("{\"type\":\"streamInfo\",\"width\":16,\"height\":16,\"fps\":60}\n".utf8)
        let port = server.start()
        let client = StreamClient()
        let first = expectation(description: "first info")
        let second = expectation(description: "second info")
        var infos = 0
        client.onInfo = { _ in
            infos += 1
            if infos == 1 { first.fulfill() } else if infos == 2 { second.fulfill() }
        }
        client.start(host: "127.0.0.1", port: port, deviceId: "x")
        client.start(host: "127.0.0.1", port: port, deviceId: "x")
        wait(for: [first], timeout: 5)
        XCTAssertEqual(server.accepted, 1, "an identical start does not reconnect")
        client.restart()
        wait(for: [second], timeout: 5)
        XCTAssertEqual(server.accepted, 2)
        client.stop()
    }

    func testKeepsTryingWhileNothingListens() throws {
        // Find a free port, then leave it closed for the first attempt.
        let probe = try Server()
        let port = probe.start()
        probe.listener.cancel()
        let client = StreamClient()
        let info = expectation(description: "info once the server appears")
        client.onInfo = { _ in info.fulfill() }
        client.start(host: "127.0.0.1", port: port, deviceId: "x")
        // Bring a server up on that port a moment later; the client's retry (1 s, 2 s, ...) finds it.
        let late = try NWListener(using: .tcp, on: NWEndpoint.Port(rawValue: UInt16(port))!)
        let queue = DispatchQueue(label: "late")
        var held: [NWConnection] = []
        late.newConnectionHandler = { c in
            held.append(c)
            c.start(queue: queue)
            c.receive(minimumIncompleteLength: 1, maximumLength: 4096) { _, _, _, _ in
                c.send(content: Data("{\"type\":\"streamInfo\",\"width\":16,\"height\":16,\"fps\":60}\n".utf8), completion: .contentProcessed { _ in })
            }
        }
        queue.asyncAfter(deadline: .now() + 1.5) { late.start(queue: queue) }
        wait(for: [info], timeout: 12)
        client.stop()
        late.cancel()
        _ = held
    }
}
