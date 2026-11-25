import Foundation
@testable import MEGA
import Testing

struct CameraUploadTelemetryPeriodTests {
    private func endParameters(
        minutes: Double = 30,
        backlogStart: Int = 0,
        backlogEnd: Int = 0,
        chargedWhileAway: Bool? = nil
    ) -> CameraUploadTelemetryParameters {
        let startedAt = Date(timeIntervalSince1970: 0)
        var period = CameraUploadPeriodState(startedAt: startedAt, backlogStart: backlogStart)
        period.chargedWhileAway = chargedWhileAway
        return period.endParameters(.appOpened, at: startedAt.addingTimeInterval(minutes * 60), backlogEnd: backlogEnd)
    }

    @Test(arguments: [
        (9.9, "<10m"), (10, "10m-1h"), (59.9, "10m-1h"), (60, "1h-4h"),
        (239.9, "1h-4h"), (240, "4h-8h"), (479.9, "4h-8h"), (480, "8h+"), (900, "8h+")
    ])
    func timeAwayIsSentAsARange(minutes: Double, range: String) {
        #expect(endParameters(minutes: minutes)["duration_bucket"] == .string(range))
    }

    @Test(arguments: [(5, 0, "1"), (5, 2, "0"), (0, 3, "0"), (0, 0, "none")])
    func backlogClearedTellsWhetherWaitingFilesWereAllUploaded(start: Int, end: Int, value: String) {
        #expect(endParameters(backlogStart: start, backlogEnd: end)["backlog_cleared"] == .string(value))
    }

    @Test(arguments: [(Bool?.none, "0"), (false, "0"), (true, "1")])
    func chargingIsSentAsText(chargedWhileAway: Bool?, value: String) {
        #expect(endParameters(chargedWhileAway: chargedWhileAway)["charged_while_away"] == .string(value))
    }

    // MARK: - Charging while away

    private func makePeriod(notingCharging isCharging: Bool, isInBackground: Bool, newIsInBackground: Bool?) -> CameraUploadPeriodState {
        var period = CameraUploadPeriodState(startedAt: Date(timeIntervalSince1970: 0), backlogStart: 0)
        period.noteCharging(isCharging, isInBackground: isInBackground, newIsInBackground: newIsInBackground)
        return period
    }

    @Test func chargingReadAtAWakeUpCounts() {
        #expect(makePeriod(notingCharging: true, isInBackground: true, newIsInBackground: nil).chargedWhileAway == true)
    }

    @Test func chargingReadOnlyOnReturningToTheForegroundDoesNotCount() {
        #expect(makePeriod(notingCharging: true, isInBackground: true, newIsInBackground: false).chargedWhileAway == nil)
    }

    @Test func chargingReadInTheForegroundDoesNotCount() {
        #expect(makePeriod(notingCharging: true, isInBackground: false, newIsInBackground: nil).chargedWhileAway == nil)
    }

    @Test func notChargingDoesNotCount() {
        #expect(makePeriod(notingCharging: false, isInBackground: true, newIsInBackground: nil).chargedWhileAway == nil)
    }

    @Test func aLaterReadingWithoutChargingKeepsTheChargingSeenEarlier() {
        var period = makePeriod(notingCharging: true, isInBackground: true, newIsInBackground: nil)

        period.noteCharging(false, isInBackground: true, newIsInBackground: nil)

        #expect(period.chargedWhileAway == true)
    }

    // MARK: - Charging while away, through CameraUploadTelemetry

    /// Runs `steps` on a telemetry whose app starts in the background, then returns charged_while_away of the
    /// cu_bg_period it sent.
    @MainActor
    private func chargedWhileAwaySent(
        by steps: (CameraUploadTelemetry, ChargingStub) -> Void
    ) -> CameraUploadTelemetryValue? {
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: directory) }
        let sink = RecordingSink()
        let charging = ChargingStub()
        let telemetry = CameraUploadTelemetry(
            sink: sink,
            stateStore: CameraUploadTelemetryStateStore(fileURL: directory.appendingPathComponent("state.json", isDirectory: false)),
            chargingReader: { charging.isCharging }
        )
        steps(telemetry, charging)
        telemetry.waitUntilQueuedWorkIsDone()
        return sink.parameters(of: "cu_bg_period").last?["charged_while_away"]
    }

    @MainActor
    @Test func chargingWhenTheAppWakesInTheBackgroundCounts() {
        let value = chargedWhileAwaySent { telemetry, charging in
            charging.isCharging = true
            telemetry.backgroundWakeDidStart(.backgroundRefresh)
            charging.isCharging = false
            telemetry.refreshMainThreadState(isInBackground: false)
        }

        #expect(value == .string("1"))
    }

    @MainActor
    @Test func chargingOnlyWhenTheAppReturnsToTheForegroundDoesNotCount() {
        let value = chargedWhileAwaySent { telemetry, charging in
            telemetry.backgroundWakeDidStart(.backgroundRefresh)
            charging.isCharging = true
            telemetry.refreshMainThreadState(isInBackground: false)
        }

        #expect(value == .string("0"))
    }

    @MainActor
    @Test func chargingWhenTheAppGoesToTheBackgroundCounts() {
        let value = chargedWhileAwaySent { telemetry, charging in
            telemetry.refreshMainThreadState(isInBackground: false)
            charging.isCharging = true
            telemetry.refreshMainThreadState(isInBackground: true)
            charging.isCharging = false
            telemetry.backgroundWakeDidStart(.backgroundRefresh)
            telemetry.refreshMainThreadState(isInBackground: false)
        }

        #expect(value == .string("1"))
    }

    /// A process launched in the background by something other than a wake-up has no period until its first wake-up,
    /// and the charging state it read at launch may be out of date by then.
    @MainActor
    @Test func chargingReadBeforeAWakeUpStartsThePeriodDoesNotCount() {
        let value = chargedWhileAwaySent { telemetry, charging in
            charging.isCharging = true
            telemetry.refreshMainThreadState(isInBackground: true)
            charging.isCharging = false
            telemetry.backgroundWakeDidStart(.backgroundRefresh)
            telemetry.refreshMainThreadState(isInBackground: false)
        }

        #expect(value == .string("0"))
    }
}

// MARK: - Test doubles

@MainActor
private final class ChargingStub {
    var isCharging = false
}

private final class RecordingSink: CameraUploadTelemetrySink, @unchecked Sendable {
    private let lock = NSLock()
    private var events: [(name: String, parameters: CameraUploadTelemetryParameters)] = []

    func logEvent(_ name: String, parameters: CameraUploadTelemetryParameters) {
        lock.withLock { events.append((name: name, parameters: parameters)) }
    }

    func setUserProperty(_ value: String?, forName name: String) { }

    func parameters(of name: String) -> [CameraUploadTelemetryParameters] {
        lock.withLock { events.filter { $0.name == name }.map(\.parameters) }
    }
}
