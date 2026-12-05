import XCTest

/// What a student does with the link from "Add iPhone or iPad": Safari downloads the profile,
/// Settings installs it. iOS checks the profile while installing, so a wrong one fails here.
/// Each step prints "MBSI step:" so the workflow can show how far it got.
final class ProfileInstallTests: XCTestCase {
    let safari = XCUIApplication(bundleIdentifier: "com.apple.mobilesafari")
    let settings = XCUIApplication(bundleIdentifier: "com.apple.Preferences")
    let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")

    func step(_ text: String) {
        print("MBSI step: \(text)")
    }

    func shot(_ name: String) {
        let a = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        a.name = name
        a.lifetime = .keepAlways
        add(a)
    }

    func find(_ app: XCUIApplication, _ predicate: String) -> XCUIElement {
        app.descendants(matching: .any).matching(NSPredicate(format: predicate)).firstMatch
    }

    /// What is on the screen, for the run's page when a step cannot find its way.
    func dump(_ app: XCUIApplication, _ title: String) {
        var labels: [String] = []
        for type in [XCUIElement.ElementType.button, .cell, .staticText] {
            for e in app.descendants(matching: type).allElementsBoundByIndex.prefix(40) where !e.label.isEmpty {
                if !labels.contains(e.label) { labels.append(e.label) }
            }
        }
        step("\(title) shows: " + labels.prefix(50).joined(separator: " | "))
    }

    /// The first button with one of these labels in Safari, Settings or SpringBoard.
    func button(_ labels: [String], timeout: TimeInterval) -> XCUIElement? {
        let end = Date().addingTimeInterval(timeout)
        repeat {
            for app in [safari, settings, springboard] {
                for label in labels {
                    let b = app.buttons[label]
                    if b.exists && b.isHittable { return b }
                }
            }
            Thread.sleep(forTimeInterval: 0.5)
        } while Date() < end
        return nil
    }

    func testInstallProfile() throws {
        continueAfterFailure = false
        guard let link = ProcessInfo.processInfo.environment["MBSI_PROFILE_URL"], let url = URL(string: link), !link.isEmpty else {
            XCTFail("MBSI_PROFILE_URL is not set")
            return
        }

        step("open the link in Safari")
        // Safari's first start can show its own welcome first: then close it and open the link again.
        var allowButton: XCUIElement? = nil
        for attempt in 1...3 {
            XCUIDevice.shared.system.open(url)
            allowButton = button(["Allow"], timeout: 25)
            if allowButton != nil { break }
            dump(safari, "Safari, try \(attempt)")
            if let skip = button(["Continue", "Not Now", "Close", "OK", "Done"], timeout: 2) { skip.tap() }
        }
        guard let allow = allowButton else {
            dump(springboard, "SpringBoard")
            shot("no allow")
            XCTFail("Safari did not offer the profile (no Allow button)")
            return
        }
        allow.tap()
        step("Safari: allowed the download")
        // iOS says "Profile Downloaded" with a Close button once it has read the profile.
        if let close = button(["Close", "OK"], timeout: 15) {
            close.tap()
            step("iOS: Profile Downloaded")
        } else {
            dump(safari, "Safari after Allow")
            dump(springboard, "SpringBoard after Allow")
        }

        settings.launch()
        // "Profile Downloaded" on the first page of Settings; on some versions only under
        // General → VPN & Device Management. A cell, a button or a text, by version.
        var entry = find(settings, "label CONTAINS[c] 'Profile Downloaded' OR label CONTAINS[c] 'Downloaded Profile'")
        if !entry.waitForExistence(timeout: 15) {
            dump(settings, "Settings first page")
            let general = find(settings, "label == 'General'")
            if general.waitForExistence(timeout: 10) {
                general.tap()
                let management = find(settings, "label CONTAINS[c] 'Device Management'")
                if management.waitForExistence(timeout: 10) {
                    management.tap()
                    step("Settings: opened VPN & Device Management")
                } else {
                    dump(settings, "General")
                }
            }
            entry = find(settings, "label CONTAINS 'MBSI' OR label CONTAINS[c] 'Downloaded'")
        }
        guard entry.waitForExistence(timeout: 10) else {
            dump(settings, "Settings now")
            shot("no profile downloaded")
            XCTFail("Settings does not show the downloaded profile")
            return
        }
        step("Settings: found \(entry.label)")
        entry.tap()
        step("Settings: opened the downloaded profile")
        shot("profile page")
        let name = settings.staticTexts.containing(NSPredicate(format: "label CONTAINS 'MBSI'")).firstMatch
        XCTAssertTrue(name.waitForExistence(timeout: 10), "The profile page does not show MBSI")
        step("Settings: the profile is called \(name.label)")

        // Install, the warning page's Install, the confirmation's Install, then Done.
        var installed = false
        for _ in 0..<6 {
            if let done = button(["Done"], timeout: 3) {
                shot("installed")
                done.tap()
                installed = true
                break
            }
            if let install = button(["Install"], timeout: 8) {
                install.tap()
                step("Settings: tapped Install")
            }
        }
        if !installed {
            dump(settings, "Settings while installing")
            shot("not installed")
            XCTFail("The profile did not finish installing")
            return
        }
        step("profile installed")

        // Installed profiles are listed under VPN & Device Management.
        settings.terminate()
        settings.launch()
        let general = settings.staticTexts["General"]
        if general.waitForExistence(timeout: 10) {
            general.tap()
            let management = settings.staticTexts.containing(NSPredicate(format: "label CONTAINS 'Device Management'")).firstMatch
            if management.waitForExistence(timeout: 10) {
                management.tap()
                let listed = settings.staticTexts.containing(NSPredicate(format: "label CONTAINS 'MBSI'")).firstMatch
                XCTAssertTrue(listed.waitForExistence(timeout: 10), "VPN & Device Management does not list MBSI")
                shot("device management")
                step("listed under VPN & Device Management")
            }
        }

        // Some traffic, so the server can see whether the simulator asks the MBSI DNS.
        safari.launch()
        XCUIDevice.shared.system.open(URL(string: "https://www.wikipedia.org/")!)
        Thread.sleep(forTimeInterval: 8)
        step("done")
    }
}
