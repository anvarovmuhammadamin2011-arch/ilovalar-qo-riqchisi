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
        XCUIDevice.shared.system.open(url)
        guard let allow = button(["Allow"], timeout: 40) else {
            shot("no allow")
            XCTFail("Safari did not offer the profile (no Allow button)")
            return
        }
        allow.tap()
        step("Safari: allowed the download")
        if let close = button(["Close", "OK"], timeout: 10) { close.tap() }
        step("profile downloaded")

        settings.launch()
        let downloaded = settings.staticTexts["Profile Downloaded"]
        guard downloaded.waitForExistence(timeout: 20) else {
            shot("no profile downloaded")
            XCTFail("Settings does not show Profile Downloaded")
            return
        }
        downloaded.tap()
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
