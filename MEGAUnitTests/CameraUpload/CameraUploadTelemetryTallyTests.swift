import AVFoundation
@testable import MEGA
import Testing

struct CameraUploadTelemetryTallyTests {
    @Test func tallyEventsSendTheErrorCodeAsText() throws {
        var state = CameraUploadTelemetryState()
        _ = state.countFailure(
            step: "export",
            error: NSError(domain: AVFoundationErrorDomain, code: AVError.Code.unknown.rawValue),
            mediaType: "video",
            failuresSinceLaunch: 8,
            failuresSinceLogin: 8,
            runGroup: [:],
            deviceNow: { [:] }
        )
        let errorCode = try #require(state.failures.keys.first?.errorCode)

        let sentCodes = state.tallyEvents.map { $0.parameters["error_code"] }

        #expect(sentCodes == [.string(String(errorCode)), .string(String(errorCode))])
    }
}
