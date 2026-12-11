import SwiftUI

@main
struct NumberFinderApp: App {
    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}

/// Localised string from Localizable.strings.
func L(_ key: String) -> String { NSLocalizedString(key, comment: "") }
