import XCTest

/// What a student does with the link from "Add iPhone or iPad": Safari downloads the profile,
/// Settings installs it. iOS checks the profile while installing, so a wrong one fails here.
/// Each step prints "MBSI step:" so the workflow can show how far it got.
/// No screenshots: on GitHub's busy Mac they time out, and a timed-out screenshot fails the test.
final class ProfileInstallTests: XCTestCase {
    let safari = XCUIApplication(bundleIdentifier: "com.apple.mobilesafari")
    let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
    let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")

    func step(_ text: String) {
        print("MBSI step: \(text)")
    }

    func find(_ app: XCUIApplication, _ predicate: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: predicate)).firstMatch
    }

    /// The labels on the screen, read from one snapshot: reading elements one by one fails
    /// the test when the screen changes in between.
    func labels(_ element: XCUIElement, textsOnly: Bool = false) -> [String] {
        var found: [String] = []
        func walk(_ s: XCUIElementSnapshot) {
            if found.count >= 80 { return }
            if !s.label.isEmpty && !found.contains(s.label) && (!textsOnly || s.elementType == .staticText) {
                found.append(s.label)
            }
            for child in s.children { walk(child) }
        }
        if let snapshot = try? element.snapshot() { walk(snapshot) }
        return found
    }

    /// Where an enabled button with one of these labels is, from one snapshot; nil if none.
    func place(_ app: XCUIApplication, _ names: [String]) -> CGRect? {
        guard let snapshot = try? app.snapshot() else { return nil }
        var found: CGRect? = nil
        func walk(_ s: XCUIElementSnapshot) {
            if found != nil { return }
            if s.elementType == .button && names.contains(s.label) && s.isEnabled && !s.frame.isEmpty {
                found = s.frame
                return
            }
            for child in s.children { walk(child) }
        }
        walk(snapshot)
        return found
    }

    /// A tap at the middle of a place on the screen.
    func tap(_ app: XCUIApplication, _ frame: CGRect) {
        app.coordinate(withNormalizedOffset: CGVector(dx: 0, dy: 0))
            .withOffset(CGVector(dx: frame.midX, dy: frame.midY)).tap()
    }

    /// What is on the screen, for the run's page when a step cannot find its way.
    func dump(_ app: XCUIApplication, _ title: String) {
        step("\(title) shows: " + labels(app).joined(separator: " | "))
    }

    /// The first button with one of these labels in Safari, Settings or SpringBoard.
    func button(_ labels: [String], timeout: TimeInterval) -> XCUIElement? {
        let end = Date().addingTimeInterval(timeout)
        repeat {
            for app in [settings, safari, springboard] {
                for label in labels {
                    let b = app.buttons[label]
                    if b.exists && b.isHittable { return b }
                }
            }
            Thread.sleep(forTimeInterval: 0.5)
        } while Date() < end
        return nil
    }

    /// General → VPN & Device Management in Settings.
    func openDeviceManagement() -> Bool {
        let general = find(settings, "label == 'General'")
        guard general.waitForExistence(timeout: 20) else {
            dump(settings, "Settings, no General")
            return false
        }
        general.tap()
        let management = find(settings, "label CONTAINS[c] 'Device Management'")
        guard management.waitForExistence(timeout: 20) else {
            dump(settings, "General")
            return false
        }
        management.tap()
        step("Settings: opened VPN & Device Management")
        return true
    }

    func testInstallProfile() throws {
        continueAfterFailure = false
        guard let link = ProcessInfo.processInfo.environment["MBSI_PROFILE_URL"], let url = URL(string: link), !link.isEmpty else {
            XCTFail("MBSI_PROFILE_URL is not set")
            return
        }

        // Safari asks "This website is trying to download a configuration profile" with
        // Ignore and Allow. Its first start can miss the link: then it is opened again.
        step("open the link in Safari")
        // On iOS 26 this question is not an alert, so it is found by its Allow button.
        var allowed = false
        for attempt in 1...5 {
            XCUIDevice.shared.system.open(url)
            if let allow = button(["Allow"], timeout: 25) {
                let question = labels(safari).first { $0.localizedCaseInsensitiveContains("configuration profile") }
                step("Safari asks: \(question ?? "(no text)")")
                // A tap while the question is still sliding in is lost: tap until it is gone.
                Thread.sleep(forTimeInterval: 1.5)
                for _ in 1...5 {
                    guard let b = button(["Allow"], timeout: 2) else { break }
                    b.tap()
                    Thread.sleep(forTimeInterval: 3)
                }
                allowed = true
                break
            }
            dump(safari, "Safari, try \(attempt)")
        }
        guard allowed else {
            dump(springboard, "SpringBoard")
            XCTFail("Safari did not offer the profile (no Allow)")
            return
        }
        step("Safari: allowed the download")

        // Then iOS says "Profile Downloaded", or why it could not read the profile.
        let words = ["Downloaded", "Review the profile", "Invalid", "Failed", "cannot be", "could not"]
        var message = ""
        let end = Date().addingTimeInterval(40)
        while message.isEmpty && Date() < end {
            for app in [safari, springboard] {
                if let said = labels(app).first(where: { l in words.contains { l.localizedCaseInsensitiveContains($0) } }) {
                    message = said
                    break
                }
            }
            if message.isEmpty { Thread.sleep(forTimeInterval: 0.5) }
        }
        dump(safari, "Safari after Allow")
        guard !message.isEmpty else {
            dump(springboard, "SpringBoard after Allow")
            XCTFail("iOS said nothing after Allow")
            return
        }
        step("iOS says: \(message)")
        guard message.localizedCaseInsensitiveContains("Downloaded") || message.localizedCaseInsensitiveContains("Review the profile") else {
            XCTFail("iOS did not take the profile: \(message)")
            return
        }

        // "Profile Downloaded" sits on the first page of Settings; if not there,
        // it is under General → VPN & Device Management.
        settings.launch()
        var entry = find(settings, "label CONTAINS[c] 'Profile Downloaded' OR label CONTAINS[c] 'Downloaded Profile'")
        if !entry.waitForExistence(timeout: 30) {
            dump(settings, "Settings first page")
            if openDeviceManagement() {
                // The profile's own row, not the "Downloaded Profile" section title above it.
                entry = find(settings, "label CONTAINS 'MBSI'")
            }
        }
        guard entry.waitForExistence(timeout: 30) else {
            dump(settings, "Settings now")
            XCTFail("Settings does not show the downloaded profile")
            return
        }
        step("Settings: found \(entry.label)")
        // The profile page has an Install button; tap the row again if it did not open.
        var opened = false
        for _ in 1...3 {
            entry.tap()
            if button(["Install"], timeout: 15) != nil { opened = true; break }
            dump(settings, "After tapping the profile")
        }
        guard opened else {
            XCTFail("The profile page did not open (no Install)")
            return
        }
        step("Settings: opened the profile page")

        // Install, the warning page's Install, the confirmation's Install, then Done.
        // Read from snapshots and tapped by place: while iOS installs, ordinary queries
        // time out, and a timed-out query fails the test.
        var installed = false
        var taps = 0
        let installEnd = Date().addingTimeInterval(150)
        while Date() < installEnd {
            if let done = place(settings, ["Done"]) {
                tap(settings, done)
                installed = true
                break
            }
            if taps < 6, let install = place(settings, ["Install"]) {
                tap(settings, install)
                taps += 1
                step("Settings: tapped Install (\(taps))")
                Thread.sleep(forTimeInterval: 3)
                continue
            }
            Thread.sleep(forTimeInterval: 1)
        }
        if !installed {
            dump(settings, "Settings while installing")
            XCTFail("The profile did not finish installing")
            return
        }
        step("profile installed")

        // Installed profiles are listed under VPN & Device Management.
        settings.terminate()
        settings.launch()
        if openDeviceManagement() {
            let listed = find(settings, "label CONTAINS 'MBSI'")
            if listed.waitForExistence(timeout: 20) {
                step("listed under VPN & Device Management: \(listed.label)")
            } else {
                dump(settings, "VPN & Device Management")
                XCTFail("VPN & Device Management does not list MBSI")
                return
            }
        }

        // Some traffic, so the server can see whether the simulator asks the MBSI DNS.
        for site in ["https://www.wikipedia.org/", "https://www.youtube.com/"] {
            XCUIDevice.shared.system.open(URL(string: site)!)
            Thread.sleep(forTimeInterval: 10)
            dump(safari, "Safari at \(site)")
        }
        step("done")
    }
}
