import AppKit
import SwiftUI
import XCTest
@testable import CoredoitMac

/// Draws every page as the owner would see it, in both looks and a narrow window. Whether they look right is for a person
/// to judge (COREDOIT_PICTURES=folder keeps them); that nothing is cut off is checked here.
@MainActor final class PictureTests: XCTestCase {
    private func programs(_ s: Stand, _ claude: Registration, _ codex: Registration, new: Bool = false) {
        s.model.show([.init(program: ClaudeCode(), registration: claude, isNew: new), .init(program: Codex(), registration: codex)])
    }

    private func pages() async -> [(String, Stand)] {
        func made(_ name: String, settled: Bool = true, _ act: (Stand) -> Void) async -> (String, Stand) {
            let s = Stand(self, settled: settled)
            s.model.start()
            await until("the search") { s.model.searched }
            programs(s, .none, .none)
            act(s)
            return (name, s)
        }
        func locked() async -> (String, Stand) { let s = Stand(self); s.vault.broken = true; s.model.start(); return ("fault-locked", s) }
        func home(_ s: Stand) { s.pair(); s.model.next(); s.model.next(); s.model.next(); programs(s, .current, .none) }
        func away(_ s: Stand) {
            s.device("connected", a)
            s.model.outside.turnOn()
            s.engine.tell("outside") { $0.state = "on"; $0.account = "me@example.com" }
            s.engine.tell("device_outside") { $0.state = "on"; $0.addr = "100.64.0.7:28471"; $0.account = "me@example.com" }
            s.engine.tell("tried_outside")
        }
        return [
            await made("number-search") { _ in },
            await made("number-found") { $0.see((a, .pair)); $0.looked(a); $0.model.type("482") },
            await made("number-wrong") { $0.see((a, .pair)); $0.looked(a); $0.model.type("111111"); $0.paired("pin", left: 2) },
            await made("number-stopped") { s in s.see((a, .pair)); s.looked(a); for i in [2, 1, 0] { s.model.type("111111"); s.paired("pin", left: i) } },
            await made("number-several") { $0.see((a, .pair), (b, .pair)); $0.looked(a); $0.looked(b) },
            await made("number-refused", settled: false) { $0.finder.refused?(true) },
            await made("programs") { $0.pair(); self.programs($0, .none, .bridge(Entry(command: "/usr/bin/python3", arguments: ["-B", "/x/codex_private.py"]))) },
            await made("programs-added") { $0.pair(); self.programs($0, .current, .absent, new: true) },
            await made("trial") { $0.pair(); $0.model.next() },
            await made("trial-done") { s in s.pair(); s.model.next(); s.device("connected", a); s.engine.tell("clients") { $0.clients = [.init(id: "1", name: "claude-code")] } },
            await made("home-connected") { s in home(s); s.device("connected", a)
                s.engine.tell("clients") { $0.clients = [.init(id: "1", name: "claude-code"), .init(id: "2", name: "codex-mcp-client")]; $0.holder = "1" } },
            await made("home-waiting") { home($0); $0.device("no_session") },
            await made("home-off") { home($0); $0.model.setOff(true) },
            await made("home-unknown") { home($0); $0.device("not_saved") },
            await made("outside-login") { s in home(s); s.device("connected", a); s.model.outside.turnOn(); s.engine.tell("outside") { $0.state = "on"; $0.account = "me@example.com" }
                s.engine.tell("device_outside") { $0.state = "login"; $0.url = "https://login.tailscale.com/a/1" } },
            await made("outside-accounts") { s in home(s); s.device("connected", a); s.model.outside.turnOn(); s.engine.tell("outside") { $0.state = "on"; $0.account = "me@example.com" }
                s.engine.tell("device_outside") { $0.state = "on"; $0.addr = "100.64.0.7:28471"; $0.account = "somebody-else@example.com" } },
            await made("outside-on") { s in home(s); away(s); s.engine.tell("device") { $0.state = "connected"; $0.route = "outside"; $0.outside = "100.64.0.7:28471" }
                s.engine.tell("used") { $0.bytes = 3_400_000 } },
            await made("outside-ending") { s in home(s); away(s)
                s.engine.tell("device_outside") { $0.state = "on"; $0.expires = Int64(Date().timeIntervalSince1970) + 86_400 * 5 }
                s.engine.tell("device") { $0.state = "unreachable"; $0.code = "tailscale_off" } },
            await made("outside-later") { s in home(s); s.device("connected", a); s.model.outside.notNow() },
            await locked(),
            await made("fault") { $0.engine.tell("error") { $0.code = "running" } },
        ]
    }

    func testEveryPageFits() async throws {
        let folder = ProcessInfo.processInfo.environment["COREDOIT_PICTURES"].map { URL(fileURLWithPath: $0) }
        for (name, s) in await pages() {
            for (look, width) in [(NSAppearance.Name.aqua, 520.0), (.darkAqua, 520), (.aqua, 440)] {
                let view = NSHostingView(rootView: RootView(model: s.model, move: {}))
                let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: width, height: 760), styleMask: [.titled], backing: .buffered, defer: false)
                window.isReleasedWhenClosed = false
                window.appearance = NSAppearance(named: look)
                window.contentView = view
                view.layoutSubtreeIfNeeded()
                try await Task.sleep(for: .milliseconds(100))
                view.layoutSubtreeIfNeeded()
                for button in Self.all(view, NSButton.self) + Self.all(view, NSTextField.self) as [NSView] where !button.isHiddenOrHasHiddenAncestor {
                    let box = button.convert(button.bounds, to: view)
                    XCTAssertTrue(box.minX >= 0 && box.maxX <= width, "\(name) \(width): \(button) at \(box)")
                }
                guard let folder, let picture = view.bitmapImageRepForCachingDisplay(in: view.bounds) else { continue }
                view.cacheDisplay(in: view.bounds, to: picture)
                try picture.representation(using: .png, properties: [:])?.write(to: folder.appendingPathComponent("\(name)-\(look == .aqua ? "light" : "dark")-\(Int(width)).png"))
                window.close()
            }
        }
    }

    private static func all<T: NSView>(_ view: NSView, _ kind: T.Type) -> [T] {
        view.subviews.flatMap { ($0 as? T).map { [$0] } ?? [] + all($0, kind) }
    }
}
