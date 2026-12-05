import XCTest
@testable import PhotoWall

final class WallProtocolTests: XCTestCase {
    private func object(_ m: FrameMessage, file: StaticString = #file, line: UInt = #line) -> [String: Any] {
        let data = WallProtocol.encode(m)
        XCTAssertEqual(data.last, 0x0A, "ends with newline", file: file, line: line)
        XCTAssertEqual(data.filter { $0 == 0x0A }.count, 1, "exactly one newline", file: file, line: line)
        let any = try? JSONSerialization.jsonObject(with: data.dropLast(), options: [])
        return (any as? [String: Any]) ?? [:]
    }

    private func decode(_ json: String) -> HostMessage? {
        return WallProtocol.decode(line: Data(json.utf8))
    }

    private func state(_ json: String, file: StaticString = #file, line: UInt = #line) -> WallState {
        guard case .state(let s)? = decode(json) else {
            XCTFail("not a state", file: file, line: line)
            return WallState()
        }
        return s
    }

    // MARK: Encoding

    func testHello() {
        let o = object(.hello(HelloInfo(id: "abc", name: "Paul's iPod", platform: "ios",
                                        widthPx: 640, heightPx: 1136, widthMm: 49.865, heightMm: 88.51)))
        XCTAssertEqual(o.count, 8)
        XCTAssertEqual(o["type"] as? String, "hello")
        XCTAssertEqual(o["id"] as? String, "abc")
        XCTAssertEqual(o["name"] as? String, "Paul's iPod")
        XCTAssertEqual(o["platform"] as? String, "ios")
        XCTAssertEqual(o["widthPx"] as? Int, 640)
        XCTAssertEqual(o["heightPx"] as? Int, 1136)
        XCTAssertEqual(o["widthMm"] as! Double, 49.865, accuracy: 1e-9)
        XCTAssertEqual(o["heightMm"] as! Double, 88.51, accuracy: 1e-9)
    }

    func testHelloPixelsAreIntegersOnTheWire() {
        let text = String(decoding: WallProtocol.encode(.hello(HelloInfo(id: "a", name: "n", widthPx: 640, heightPx: 1136, widthMm: 1, heightMm: 2))), as: UTF8.self)
        XCTAssertTrue(text.contains("\"widthPx\":640"), text)
        XCTAssertTrue(text.contains("\"heightPx\":1136"), text)
    }

    func testNameWithNewlineQuotesAndUnicodeStaysOnOneLine() {
        let name = "Line1\nLine2 \"quoted\" \\ é ✓ \u{2028}"
        let o = object(.hello(HelloInfo(id: "a", name: name, widthPx: 1, heightPx: 1, widthMm: 1, heightMm: 1)))
        XCTAssertEqual(o["name"] as? String, name)
    }

    func testPing() {
        XCTAssertEqual(String(decoding: WallProtocol.encode(.ping()), as: UTF8.self), "{\"type\":\"ping\"}\n")
    }

    func testSetMode() {
        var o = object(.setMode(.arrange))
        XCTAssertEqual(o["type"] as? String, "setMode")
        XCTAssertEqual(o["mode"] as? String, "arrange")
        o = object(.setMode(.photo))
        XCTAssertEqual(o["mode"] as? String, "photo")
        XCTAssertEqual(o.count, 2)
    }

    func testMoveDevice() {
        let o = object(.moveDevice(id: "dev", x: -12.5, y: 30.25))
        XCTAssertEqual(o["type"] as? String, "moveDevice")
        XCTAssertEqual(o["id"] as? String, "dev")
        XCTAssertEqual(o["x"] as? Double, -12.5)
        XCTAssertEqual(o["y"] as? Double, 30.25)
        XCTAssertEqual(o.count, 4)
    }

    func testSetDeviceOnlyIncludesGivenFields() {
        var o = object(.setDevice(id: "dev", scale: 1.01, bezelX: nil, bezelY: nil))
        XCTAssertEqual(o["type"] as? String, "setDevice")
        XCTAssertEqual(o["id"] as? String, "dev")
        XCTAssertEqual(o["scale"] as! Double, 1.01, accuracy: 1e-12)
        XCTAssertNil(o["bezelX"])
        XCTAssertNil(o["bezelY"])
        o = object(.setDevice(id: "dev", scale: nil, bezelX: 3.5, bezelY: 8.5))
        XCTAssertNil(o["scale"])
        XCTAssertEqual(o["bezelX"] as? Double, 3.5)
        XCTAssertEqual(o["bezelY"] as? Double, 8.5)
    }

    func testSetImageSetBrightnessForget() {
        var o = object(.setImage(url: "https://example.com/a b.jpg?x=1&y=\"2\""))
        XCTAssertEqual(o["type"] as? String, "setImage")
        XCTAssertEqual(o["url"] as? String, "https://example.com/a b.jpg?x=1&y=\"2\"")
        o = object(.setBrightness(0.65))
        XCTAssertEqual(o["type"] as? String, "setBrightness")
        XCTAssertEqual(o["value"] as! Double, 0.65, accuracy: 1e-12)
        o = object(.forget(id: "gone"))
        XCTAssertEqual(o["type"] as? String, "forget")
        XCTAssertEqual(o["id"] as? String, "gone")
    }

    func testNonFiniteNumbersDoNotCrashEncoding() {
        var o = object(.moveDevice(id: "d", x: .nan, y: .infinity))
        XCTAssertEqual(o["x"] as? Double, 0)
        XCTAssertEqual(o["y"] as? Double, 0)
        o = object(.setBrightness(-.infinity))
        XCTAssertEqual(o["value"] as? Double, 0)
        o = object(.hello(HelloInfo(id: "a", name: "n", widthPx: 1, heightPx: 1, widthMm: .nan, heightMm: .infinity)))
        XCTAssertEqual(o["widthMm"] as? Double, 0)
    }

    // MARK: Decoding

    func testPongAndError() {
        XCTAssertEqual(decode("{\"type\":\"pong\"}"), .pong(t: nil, host: nil))
        XCTAssertEqual(decode("{\"type\":\"pong\",\"extra\":[1,2,3]}"), .pong(t: nil, host: nil))
        XCTAssertEqual(decode("{\"type\":\"error\",\"message\":\"image download failed\"}"), .error(message: "image download failed"))
        XCTAssertEqual(decode("{\"type\":\"error\"}"), .error(message: ""))
        XCTAssertEqual(decode("{\"type\":\"error\",\"message\":42}"), .error(message: ""))
    }

    func testSpecExampleState() {
        let json = """
        {"type":"state","rev":42,"mode":"photo","brightness":0.6,\
        "image":{"rev":3,"width":2048,"height":1365,"port":47802,"url":"http://example.com/a.jpg"},\
        "devices":[{"id":"abc","name":"Jelly-Pro","platform":"android","order":1,"online":true,\
        "widthPx":240,"heightPx":432,"widthMm":30.5,"heightMm":54.9,"scale":1.0,"x":0.0,"y":0.0,"bezelX":3.0,"bezelY":8.0}]}
        """
        let s = state(json)
        XCTAssertEqual(s.rev, 42)
        XCTAssertEqual(s.mode, .photo)
        XCTAssertEqual(s.brightness, 0.6)
        XCTAssertEqual(s.image, WallImage(rev: 3, width: 2048, height: 1365, port: 47802, url: "http://example.com/a.jpg"))
        XCTAssertEqual(s.devices, [WallDevice(id: "abc", name: "Jelly-Pro", platform: "android", order: 1, online: true,
                                              widthPx: 240, heightPx: 432, widthMm: 30.5, heightMm: 54.9,
                                              scale: 1.0, x: 0, y: 0, bezelX: 3.0, bezelY: 8.0)])
        XCTAssertEqual(s.device(withId: "abc")?.name, "Jelly-Pro")
        XCTAssertNil(s.device(withId: "nope"))
    }

    func testArrangeModeNullImageAndSeveralDevices() {
        let s = state("""
        {"type":"state","rev":7,"mode":"arrange","brightness":1,"image":null,\
        "devices":[{"id":"a","order":1,"online":true,"x":-5.5,"y":2},{"id":"b","order":2,"online":false,"scale":0.5}]}
        """)
        XCTAssertEqual(s.mode, .arrange)
        XCTAssertNil(s.image)
        XCTAssertEqual(s.devices.count, 2)
        XCTAssertEqual(s.devices[0].x, -5.5)
        XCTAssertEqual(s.devices[0].y, 2)
        XCTAssertTrue(s.devices[0].online)
        XCTAssertFalse(s.devices[1].online)
        XCTAssertEqual(s.devices[1].scale, 0.5)
    }

    func testMissingFieldsGetDefaults() {
        let s = state("{\"type\":\"state\"}")
        XCTAssertEqual(s, WallState(rev: 0, mode: .photo, brightness: 1.0, image: nil, devices: []))
        let d = state("{\"type\":\"state\",\"devices\":[{\"id\":\"a\"}]}").devices[0]
        XCTAssertEqual(d, WallDevice(id: "a", name: "", platform: "", order: 0, online: false, widthPx: 0, heightPx: 0,
                                     widthMm: 0, heightMm: 0, scale: 1.0, x: 0, y: 0, bezelX: 3.0, bezelY: 8.0))
    }

    func testCamerasDecodesAndDefaultsToFalse() {
        XCTAssertFalse(state("{\"type\":\"state\"}").cameras)
        XCTAssertTrue(state("{\"type\":\"state\",\"cameras\":true}").cameras)
        XCTAssertFalse(state("{\"type\":\"state\",\"cameras\":false}").cameras)
        XCTAssertFalse(state("{\"type\":\"state\",\"cameras\":\"yes\"}").cameras)
        XCTAssertFalse(state("{\"type\":\"state\",\"cameras\":null}").cameras)
        XCTAssertFalse(state("{\"type\":\"state\",\"effects\":{\"cameras\":true}}").cameras, "top-level only")
    }

    func testRemovedFieldsFromAnOlderHostAreTolerated() {
        let s = state("{\"type\":\"state\",\"rev\":7,\"cameras\":true,\"calibration\":{\"devices\":{\"a\":{\"yaw\":1}}},"
            + "\"effects\":{\"audience\":true,\"drift\":true}}")
        var expected = state("{\"type\":\"state\",\"rev\":7,\"effects\":{\"drift\":true}}")
        XCTAssertEqual(expected.rev, 7)
        expected.cameras = true
        XCTAssertEqual(s, expected)
    }

    func testSetCameras() {
        let on = object(.setCameras(on: true))
        XCTAssertEqual(Set(on.keys), ["type", "on"])
        XCTAssertEqual(on["type"] as? String, "setCameras")
        XCTAssertEqual(on["on"] as? Bool, true)
        XCTAssertEqual(object(.setCameras(on: false))["on"] as? Bool, false)
    }

    func testUnknownFieldsAndUnknownModeAreTolerated() {
        let s = state("""
        {"type":"state","rev":1,"mode":"disco","future":{"a":[1,2]},"brightness":0.5,\
        "image":{"rev":1,"width":10,"height":20,"port":47802,"etag":"x"},\
        "devices":[{"id":"a","colour":"red","nested":{"deep":true}}]}
        """)
        XCTAssertEqual(s.mode, .photo)
        XCTAssertEqual(s.image?.url, "")
        XCTAssertEqual(s.image?.height, 20)
        XCTAssertEqual(s.devices.count, 1)
    }

    func testWrongTypesFallBackToDefaults() {
        let s = state("""
        {"type":"state","rev":"x","mode":5,"brightness":"bright","image":"nope",\
        "devices":[{"id":"a","name":7,"order":"1","online":"yes","widthPx":"240","scale":null,"x":[1],"bezelX":{}},\
        {"id":5},{"name":"no id"},"junk",null,{"id":""}]}
        """)
        XCTAssertEqual(s.rev, 0)
        XCTAssertEqual(s.mode, .photo)
        XCTAssertEqual(s.brightness, 1.0)
        XCTAssertNil(s.image)
        XCTAssertEqual(s.devices.count, 1)
        XCTAssertEqual(s.devices[0], WallDevice(id: "a"))
    }

    func testDevicesNotAnArray() {
        XCTAssertEqual(state("{\"type\":\"state\",\"devices\":{\"id\":\"a\"}}").devices, [])
        XCTAssertEqual(state("{\"type\":\"state\",\"devices\":null}").devices, [])
    }

    func testDuplicateIdsKeepFirst() {
        let s = state("{\"type\":\"state\",\"devices\":[{\"id\":\"a\",\"order\":1},{\"id\":\"a\",\"order\":2},{\"id\":\"b\",\"order\":3}]}")
        XCTAssertEqual(s.devices.map { $0.order }, [1, 3])
    }

    func testBrightnessIsClamped() {
        XCTAssertEqual(state("{\"type\":\"state\",\"brightness\":7}").brightness, 1.0)
        XCTAssertEqual(state("{\"type\":\"state\",\"brightness\":0}").brightness, 0.05)
        XCTAssertEqual(state("{\"type\":\"state\",\"brightness\":-1}").brightness, 0.05)
    }

    func testHugeNumbersDoNotCrash() {
        let s = state("""
        {"type":"state","rev":1e300,"brightness":1e300,\
        "image":{"rev":99999999999999999999999,"width":-1e300,"height":1e18,"port":1e30},\
        "devices":[{"id":"a","order":1e40,"widthPx":1e308,"widthMm":1e-320,"scale":1e308,"x":-1e308}]}
        """)
        XCTAssertEqual(s.rev, 0)
        XCTAssertEqual(s.brightness, 1.0)
        XCTAssertEqual(s.image?.rev, 0)
        XCTAssertEqual(s.image?.width, 0)
        XCTAssertEqual(s.image?.height, 0)
        XCTAssertEqual(s.image?.port, 0)
        XCTAssertEqual(s.devices.count, 1)
        XCTAssertEqual(s.devices.first?.order, 0)
        // The geometry survives whatever came through.
        XCTAssertNil(Geometry.imageFrame(deviceId: "a", devices: s.devices, imageWidth: 100, imageHeight: 100))
        XCTAssertNil(Geometry.imageFrame(deviceId: "a", devices: s.devices, imageWidth: 0, imageHeight: 0))
    }

    /// Numbers that overflow a double either make the whole line malformed (ignored) or are
    /// replaced by defaults, depending on the OS's JSON parser. Never a crash, never non-finite.
    func testOverflowingNumbersAreRejectedOrSanitised() {
        let message = decode("{\"type\":\"state\",\"brightness\":1e999,\"devices\":[{\"id\":\"a\",\"scale\":1e999,\"x\":-1e999}]}")
        if case .state(let s)? = message {
            XCTAssertTrue(s.brightness.isFinite)
            XCTAssertTrue(s.devices.allSatisfy { $0.scale.isFinite && $0.x.isFinite })
        } else {
            XCTAssertNil(message)
        }
    }

    func testDeviceCountIsCapped() {
        let devices = (0..<2000).map { "{\"id\":\"d\($0)\"}" }.joined(separator: ",")
        let s = state("{\"type\":\"state\",\"devices\":[\(devices)]}")
        XCTAssertEqual(s.devices.count, WallProtocol.maxDevices)
    }

    func testLongStringsAreTruncated() {
        let long = String(repeating: "n", count: 10_000)
        let s = state("{\"type\":\"state\",\"devices\":[{\"id\":\"a\",\"name\":\"\(long)\"}]}")
        XCTAssertEqual(s.devices[0].name.count, WallProtocol.maxStringLength)
        let longId = String(repeating: "i", count: 500)
        XCTAssertEqual(state("{\"type\":\"state\",\"devices\":[{\"id\":\"\(longId)\"}]}").devices.count, 0)
    }

    func testMalformedAndUnknownLinesAreIgnored() {
        XCTAssertNil(decode(""))
        XCTAssertNil(decode("not json"))
        XCTAssertNil(decode("{\"type\":\"state\""))
        XCTAssertNil(decode("[1,2,3]"))
        XCTAssertNil(decode("\"pong\""))
        XCTAssertNil(decode("42"))
        XCTAssertNil(decode("null"))
        XCTAssertNil(decode("{}"))
        XCTAssertNil(decode("{\"type\":5}"))
        XCTAssertNil(decode("{\"type\":\"somethingNew\",\"x\":1}"))
        XCTAssertNil(decode("{\"type\":\"PONG\"}"))
        XCTAssertNil(WallProtocol.decode(line: Data([0xFF, 0xFE, 0x00, 0x80, 0x7B])))
        XCTAssertNil(WallProtocol.decode(line: Data([0x7B, 0x22, 0xC3, 0x28, 0x22, 0x7D])), "invalid UTF-8")
    }

    func testDeeplyNestedJSONDoesNotCrash() {
        let deep = String(repeating: "[", count: 5000) + String(repeating: "]", count: 5000)
        XCTAssertNil(decode(deep))
        _ = decode("{\"type\":\"state\",\"devices\":\(deep)}")
    }

    func testOversizedLineIsRejected() {
        let big = "{\"type\":\"error\",\"message\":\"" + String(repeating: "x", count: WallProtocol.maxLineLength) + "\"}"
        XCTAssertNil(decode(big))
    }

    func testStateSurvivesFramerRoundTrip() {
        var framer = LineFramer()
        let wire = Data("{\"type\":\"pong\"}\n{\"type\":\"state\",\"rev\":9,\"mode\":\"arrange\"}\n{\"type\":\"wat\"}\n".utf8)
        var messages: [HostMessage] = []
        for chunk in stride(from: 0, to: wire.count, by: 7) {
            for line in framer.append(wire.subdata(in: chunk..<min(chunk + 7, wire.count))) {
                if let m = WallProtocol.decode(line: line) { messages.append(m) }
            }
        }
        XCTAssertEqual(messages.count, 2)
        XCTAssertEqual(messages.first, .pong(t: nil, host: nil))
        guard case .state(let s)? = messages.last else { return XCTFail() }
        XCTAssertEqual(s.rev, 9)
        XCTAssertEqual(s.mode, .arrange)
    }

    // MARK: Image URL, host address

    func testImageURL() {
        XCTAssertEqual(WallProtocol.imageURL(host: "192.168.1.50", port: 47802, rev: 3)?.absoluteString, "http://192.168.1.50:47802/image/3")
        XCTAssertEqual(WallProtocol.imageURL(host: "host.local", port: 47802, rev: 0)?.absoluteString, "http://host.local:47802/image/0")
        XCTAssertEqual(WallProtocol.imageURL(host: "fe80::1", port: 47802, rev: 12)?.absoluteString, "http://[fe80::1]:47802/image/12")
        XCTAssertEqual(WallProtocol.imageURL(host: "fe80::1%en0", port: 47802, rev: 1)?.absoluteString, "http://[fe80::1%25en0]:47802/image/1")
        XCTAssertNil(WallProtocol.imageURL(host: "", port: 47802, rev: 1))
        XCTAssertNil(WallProtocol.imageURL(host: "h", port: 0, rev: 1))
        XCTAssertNil(WallProtocol.imageURL(host: "h", port: 70000, rev: 1))
        XCTAssertNil(WallProtocol.imageURL(host: "h", port: 47802, rev: -1))
    }

    func testHostAddressNormalize() {
        XCTAssertEqual(HostAddress.normalize(" 192.168.1.50 \n"), "192.168.1.50")
        XCTAssertEqual(HostAddress.normalize("pixel.local"), "pixel.local")
        XCTAssertEqual(HostAddress.normalize("[fe80::1%en0]"), "fe80::1%en0")
        XCTAssertNil(HostAddress.normalize(nil))
        XCTAssertNil(HostAddress.normalize(""))
        XCTAssertNil(HostAddress.normalize("   "))
        XCTAssertNil(HostAddress.normalize("http://192.168.1.50"))
        XCTAssertNil(HostAddress.normalize("192.168.1.50/path"))
        XCTAssertNil(HostAddress.normalize("a b"))
        XCTAssertNil(HostAddress.normalize("host\u{0}name"))
        XCTAssertNil(HostAddress.normalize(String(repeating: "a", count: 254)))
    }
}
