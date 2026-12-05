import SwiftUI

/// Only there so the UI test has an app to belong to; the test works in Safari and Settings.
@main
struct HostApp: App {
    var body: some Scene {
        WindowGroup {
            Text("MBSI simulator test")
        }
    }
}
