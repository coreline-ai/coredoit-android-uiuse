import Foundation
import XCTest
@testable import CoredoitMac

@MainActor final class StandEngine: Engine {
    var heard: ((News) -> Void)?
    var ended: (() -> Void)?
    var orders: [Order] = []
    var starts = 0
    var answers = true // says "ready"
    func start() { starts += 1 }
    func stop() {}
    func send(_ order: Order) {
        orders.append(order)
        if order.op == "start", answers { heard?(News("ready")) }
    }
    func all(_ op: String) -> [Order] { orders.filter { $0.op == op } }
    func tell(_ event: String, _ fill: (inout News) -> Void = { _ in }) {
        var n = News(event)
        fill(&n)
        heard?(n)
    }
}

@MainActor final class StandFinder: Finder {
    var changed: (([Found]) -> Void)?
    var refused: ((Bool) -> Void)?
    func start() {}
}

final class StandVault: Vault {
    var saved: Saved?
    var broken = false
    var writes = 0
    func load() throws -> Saved? { if broken { throw CocoaError(.fileReadUnknown) }; return saved }
    func save(_ s: Saved) throws { if broken { throw CocoaError(.fileReadUnknown) }; writes += 1; saved = s }
}

/// An app without a network, a keychain or a real AI program.
@MainActor final class Stand {
    let engine = StandEngine(), finder = StandFinder(), vault = StandVault()
    let preferences: UserDefaults
    let folder: URL
    var model: Model!

    init(_ test: XCTestCase, programs: [any Program] = [], settled: Bool = true) {
        folder = FileManager.default.temporaryDirectory.appendingPathComponent("cdm-" + UUID().uuidString)
        try! FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        let suite = "coredoit-test-" + UUID().uuidString
        preferences = UserDefaults(suiteName: suite)!
        let folder = folder
        test.addTeardownBlock { try? FileManager.default.removeItem(at: folder); UserDefaults().removePersistentDomain(forName: suite) }
        renew(programs: programs, settled: settled)
    }

    /// The app is closed and opened again.
    func renew(programs: [any Program] = [], settled: Bool = true) {
        let apps = folder.appendingPathComponent("Applications")
        let bundle = (settled ? apps : folder).appendingPathComponent("Coredoit Android Use.app")
        engine.orders = []
        model = Model(engine: engine, finder: finder, vault: vault, preferences: preferences, location: Location(bundle: bundle, folders: [apps]),
                      socket: folder.appendingPathComponent("mcp.sock").path, version: "0.1.0", computer: "서재 Mac", programs: programs,
                      environment: ["HOME": folder.path, "PATH": "/usr/bin:/bin"], tailnet: folder.appendingPathComponent("tailnet").path)
    }

    func see(_ list: (String, Found.Mode)...) {
        finder.changed?(list.map { Found(name: "coredoit-" + $0.0, addr: $0.0, mode: $0.1) })
    }
    func looked(_ addr: String, _ code: String = "") { engine.tell("looked") { $0.addr = addr; $0.code = code } }
    func paired(_ code: String, left: Int = 0, key: String = "k1", name: String = "거실 태블릿", once: Bool = false) {
        engine.tell("paired") { $0.code = code; $0.left = left; $0.addr = "192.168.0.148:28471"; if code.isEmpty { $0.key = key; $0.name = name; $0.once = once } }
    }
    func device(_ state: String, _ addr: String = "") { engine.tell("device") { $0.state = state; $0.route = addr.isEmpty ? "" : "wifi " + addr } }

    /// Through the whole first connection.
    func pair(once: Bool = false) {
        see((a, .pair))
        looked(a)
        model.type("482913")
        paired("", once: once)
    }
}

let a = "192.168.0.148:28471", b = "192.168.0.9:28471"

@MainActor func until(_ what: String, _ seconds: Double = 20, _ done: () -> Bool) async {
    let end = Date().addingTimeInterval(seconds)
    while !done() {
        if Date() > end { return XCTFail("not in time: " + what) }
        try? await Task.sleep(for: .milliseconds(20))
    }
}
