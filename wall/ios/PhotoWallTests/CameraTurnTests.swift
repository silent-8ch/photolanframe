import AVFoundation
import XCTest
@testable import PhotoWall

/// PROTOCOL.md "Camera turn".
final class CameraTurnTests: XCTestCase {
    func testRunsOnlyWhenStateSaysOnInPhotoModeWhileActive() {
        XCTAssertTrue(CameraTurn.shouldRun(cameras: true, mode: .photo, active: true))
        XCTAssertFalse(CameraTurn.shouldRun(cameras: false, mode: .photo, active: true))
        XCTAssertFalse(CameraTurn.shouldRun(cameras: true, mode: .arrange, active: true))
        XCTAssertFalse(CameraTurn.shouldRun(cameras: true, mode: .photo, active: false))
    }

    func testNoStateYetKeepsTheCameraOff() {
        XCTAssertFalse(CameraTurn.shouldRun(cameras: nil, mode: .photo, active: true))
        XCTAssertFalse(CameraTurn.shouldRun(cameras: nil, mode: .arrange, active: false))
    }

    func testEveryOtherCombinationIsOff() {
        for cameras in [Bool?.none, false, true] {
            for mode in [WallMode.photo, .arrange] {
                for active in [false, true] {
                    let expected = cameras == true && mode == .photo && active
                    XCTAssertEqual(CameraTurn.shouldRun(cameras: cameras, mode: mode, active: active), expected)
                }
            }
        }
    }

    func testAMissingCamerasFieldNeverStartsTheCamera() {
        guard case .state(let s)? = WallProtocol.decode(line: Data("{\"type\":\"state\",\"mode\":\"photo\"}".utf8)) else {
            return XCTFail("no state")
        }
        XCTAssertFalse(CameraTurn.shouldRun(cameras: s.cameras, mode: s.mode, active: true))
    }

    func testPreviewOrientationFollowsTheInterfaceAsMounted() {
        XCTAssertEqual(CameraTurn.previewOrientation(interface: .portrait), .portrait)
        XCTAssertEqual(CameraTurn.previewOrientation(interface: .landscapeLeft), .landscapeLeft)
        XCTAssertEqual(CameraTurn.previewOrientation(interface: .portraitUpsideDown), .portraitUpsideDown)
        XCTAssertEqual(CameraTurn.previewOrientation(interface: .landscapeRight), .landscapeRight)
        XCTAssertEqual(CameraTurn.previewOrientation(interface: Rotation.orientation(for: 90)), .landscapeLeft)
        XCTAssertEqual(CameraTurn.previewOrientation(interface: Rotation.orientation(for: 270)), .landscapeRight)
    }

    func testPreviewOrientationRawValuesAreAVFoundations() {
        XCTAssertEqual(CameraPreviewOrientation.portrait.rawValue, AVCaptureVideoOrientation.portrait.rawValue)
        XCTAssertEqual(CameraPreviewOrientation.portraitUpsideDown.rawValue, AVCaptureVideoOrientation.portraitUpsideDown.rawValue)
        XCTAssertEqual(CameraPreviewOrientation.landscapeRight.rawValue, AVCaptureVideoOrientation.landscapeRight.rawValue)
        XCTAssertEqual(CameraPreviewOrientation.landscapeLeft.rawValue, AVCaptureVideoOrientation.landscapeLeft.rawValue)
        for o in WallOrientation.allCases {
            XCTAssertNotNil(AVCaptureVideoOrientation(rawValue: CameraTurn.previewOrientation(interface: o).rawValue))
        }
    }
}
