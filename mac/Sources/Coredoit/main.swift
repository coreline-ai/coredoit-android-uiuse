import AppKit
import CoredoitMac

let app = NSApplication.shared
let delegate = MainActor.assumeIsolated { AppDelegate(background: CommandLine.arguments.contains("--background")) }
app.delegate = delegate
app.run()
