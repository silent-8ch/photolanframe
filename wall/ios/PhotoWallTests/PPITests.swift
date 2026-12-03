import XCTest
@testable import PhotoWall

final class PPITests: XCTestCase {
    func testIPodTouch() {
        for model in ["iPod5,1", "iPod7,1", "iPod9,1"] {
            XCTAssertEqual(PPI.lookup(model: model, isPad: false, scale: 2), 326, model)
        }
        XCTAssertEqual(PPI.lookup(model: "iPod10,1", isPad: false, scale: 3), 326, "unknown iPods are still 326")
    }

    func testKnownIPhones() {
        let expected: [String: Double] = [
            "iPhone6,1": 326, "iPhone7,2": 326, "iPhone7,1": 401, "iPhone8,1": 326, "iPhone8,2": 401,
            "iPhone8,4": 326, "iPhone9,1": 326, "iPhone9,2": 401, "iPhone10,4": 326, "iPhone10,5": 401,
            "iPhone10,3": 458, "iPhone10,6": 458, "iPhone11,2": 458, "iPhone11,6": 458, "iPhone11,8": 326,
            "iPhone12,1": 326, "iPhone12,3": 458, "iPhone12,5": 458, "iPhone12,8": 326,
            "iPhone13,1": 476, "iPhone13,2": 460, "iPhone13,3": 460, "iPhone13,4": 458,
            "iPhone14,4": 476, "iPhone14,5": 460, "iPhone14,2": 460, "iPhone14,3": 458,
            "iPhone14,6": 326, "iPhone14,7": 460, "iPhone14,8": 458
        ]
        for (model, ppi) in expected {
            // Deliberately wrong idiom/scale: the table must win over the fallback.
            XCTAssertEqual(PPI.lookup(model: model, isPad: true, scale: 1), ppi, model)
        }
    }

    func testNewerIPhonesAre460() {
        for model in ["iPhone15,2", "iPhone15,4", "iPhone16,1", "iPhone17,3", "iPhone18,3", "iPhone99,9"] {
            XCTAssertEqual(PPI.lookup(model: model, isPad: false, scale: 2), 460, model)
        }
    }

    func testIPads() {
        for model in ["iPad4,4", "iPad4,9", "iPad5,1", "iPad5,2", "iPad11,1", "iPad14,2", "iPad16,1"] {
            XCTAssertEqual(PPI.lookup(model: model, isPad: true, scale: 2), 326, "mini \(model)")
        }
        for model in ["iPad4,1", "iPad5,3", "iPad6,11", "iPad7,5", "iPad8,1", "iPad13,4", "iPad16,3", "iPad99,1"] {
            XCTAssertEqual(PPI.lookup(model: model, isPad: true, scale: 2), 264, model)
        }
    }

    func testFallbackFromIdiomAndScale() {
        XCTAssertEqual(PPI.lookup(model: "", isPad: false, scale: 2), 326)
        XCTAssertEqual(PPI.lookup(model: "", isPad: false, scale: 3), 460)
        XCTAssertEqual(PPI.lookup(model: "", isPad: true, scale: 2), 264)
        XCTAssertEqual(PPI.lookup(model: "arm64", isPad: false, scale: 3), 460)
        XCTAssertEqual(PPI.lookup(model: "x86_64", isPad: true, scale: 2), 264)
        XCTAssertEqual(PPI.lookup(model: "iPhone", isPad: false, scale: 2), 326)
        XCTAssertEqual(PPI.lookup(model: "iPhone1,2,3", isPad: false, scale: 3), 460)
        XCTAssertEqual(PPI.lookup(model: "AppleTV5,3", isPad: false, scale: 2), 326)
        XCTAssertEqual(PPI.fallback(isPad: false, scale: 1), 326)
    }

    func testParse() {
        XCTAssertEqual(PPI.parse("iPhone10,3")?.family, "iPhone")
        XCTAssertEqual(PPI.parse("iPhone10,3")?.major, 10)
        XCTAssertEqual(PPI.parse("iPhone10,3")?.minor, 3)
        XCTAssertEqual(PPI.parse("iPod7,1")?.family, "iPod")
        XCTAssertNil(PPI.parse("arm64"))
        XCTAssertNil(PPI.parse(""))
        XCTAssertNil(PPI.parse("7,1"))
        XCTAssertNil(PPI.parse("iPhone,"))
    }

    func testMillimetres() {
        XCTAssertEqual(PPI.millimetres(pixels: 326, ppi: 326), 25.4, accuracy: 1e-12)
        XCTAssertEqual(PPI.millimetres(pixels: 640, ppi: 326), 49.8650306748, accuracy: 1e-9)
        XCTAssertEqual(PPI.millimetres(pixels: 1136, ppi: 326), 88.5104294479, accuracy: 1e-9)
        XCTAssertEqual(PPI.millimetres(pixels: 100, ppi: 0), 0)
        XCTAssertEqual(PPI.millimetres(pixels: .nan, ppi: 326), 0)
    }

    /// iPod touch 6: 320x568 pt at nativeScale 2 -> 640x1136 px, 49.87 x 88.51 mm (a 4" diagonal).
    func testSurfaceIPodTouchPortraitAndLandscape() {
        let p = PPI.surface(widthPoints: 320, heightPoints: 568, nativeScale: 2, ppi: 326)!
        XCTAssertEqual(p.widthPx, 640)
        XCTAssertEqual(p.heightPx, 1136)
        XCTAssertEqual(p.widthMm, 49.8650306748, accuracy: 1e-9)
        XCTAssertEqual(p.heightMm, 88.5104294479, accuracy: 1e-9)
        let diagonalInches = (p.widthMm * p.widthMm + p.heightMm * p.heightMm).squareRoot() / 25.4
        XCTAssertEqual(diagonalInches, 4.0, accuracy: 0.01)
        let l = PPI.surface(widthPoints: 568, heightPoints: 320, nativeScale: 2, ppi: 326)!
        XCTAssertEqual(l.widthPx, 1136)
        XCTAssertEqual(l.heightPx, 640)
        XCTAssertEqual(l.widthMm, p.heightMm, accuracy: 1e-12)
    }

    /// Plus phones render at 3x but the panel is 1080x1920: nativeScale 2.608 gives real pixels.
    func testSurfaceUsesNativeScale() {
        let s = PPI.surface(widthPoints: 414, heightPoints: 736, nativeScale: 1080.0 / 414.0, ppi: 401)!
        XCTAssertEqual(s.widthPx, 1080)
        XCTAssertEqual(s.heightPx, 1920)
        XCTAssertEqual(s.widthMm, 68.4089775561, accuracy: 1e-9)
    }

    func testSurfaceRejectsEmptyOrAbsurdSizes() {
        XCTAssertNil(PPI.surface(widthPoints: 0, heightPoints: 568, nativeScale: 2, ppi: 326))
        XCTAssertNil(PPI.surface(widthPoints: 320, heightPoints: 0, nativeScale: 2, ppi: 326))
        XCTAssertNil(PPI.surface(widthPoints: 320, heightPoints: 568, nativeScale: 0, ppi: 326))
        XCTAssertNil(PPI.surface(widthPoints: .nan, heightPoints: 568, nativeScale: 2, ppi: 326))
        XCTAssertNil(PPI.surface(widthPoints: 1e9, heightPoints: 568, nativeScale: 2, ppi: 326))
    }
}
