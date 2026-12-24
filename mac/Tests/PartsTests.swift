import CryptoKit
import dnssd
import XCTest
@testable import CoredoitMac

/// The pieces that touch the system: another process, Bonjour and what stays on this Mac.
@MainActor final class PartsTests: XCTestCase {
    func testLinesArriveInPieces() {
        let l = Lines()
        XCTAssertEqual(l.add(Data("{\"a\"".utf8)), [])
        XCTAssertEqual(l.add(Data(":1}\n{}\n\nx".utf8)).map { String(decoding: $0, as: UTF8.self) }, ["{\"a\":1}", "{}", ""])
        XCTAssertEqual(l.add(Data("\n".utf8)), [Data("x".utf8)])
    }

    func testAnEngineThatAnswersAndDies() async throws {
        let program = FileManager.default.temporaryDirectory.appendingPathComponent("cde-" + UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: program) }
        try #"""
        #!/bin/sh
        while read -r line; do
          case "$line" in
            *die*) exit 3;;
            *) printf '%s\n' 'not json' '{"event":"device","state":"connected","route":"wifi 1.2.3.4:5","extra":[1]}';;
          esac
        done
        : > "$0.closed"
        """#.write(to: program, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: program.path)
        let e = EngineProcess(program: program)
        var news: [News] = [], ends = 0
        e.heard = { news.append($0) }
        e.ended = { ends += 1 }
        e.send(Order("early")) // nobody there yet
        e.start()
        e.send(Order("check"))
        await until("an answer") { news.count == 1 }
        XCTAssertEqual(news.first?.route, "wifi 1.2.3.4:5")
        e.send(Order("die"))
        await until("the end") { ends == 1 }
        e.send(Order("late"))
        e.start()
        e.send(Order("check"))
        await until("a new answer") { news.count == 2 }
        // Stopped on purpose: no end is told, and the program goes when its input does.
        e.stop()
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(ends, 1)
        let gone = EngineProcess(program: program.appendingPathComponent("nothing"))
        gone.ended = { ends += 1 }
        gone.start()
        await until("a failed start") { ends == 2 }
    }

    func testBonjourFindsWhatIsAnnounced() async throws {
        let finder = Bonjour(type: "_coredoit-try._tcp")
        var seen: [Found] = [], refused = false
        finder.changed = { seen = $0 }
        finder.refused = { refused = refused || $0 }
        finder.start()
        func announce(_ name: String, _ mode: String) -> Query {
            var txt = TXTRecordRef()
            TXTRecordCreate(&txt, 0, nil)
            defer { TXTRecordDeallocate(&txt) }
            _ = mode.withCString { TXTRecordSetValue(&txt, "mode", UInt8(mode.utf8.count), $0) }
            let q = Query()
            q.began(DNSServiceRegister(&q.ref, 0, 0, name, "_coredoit-try._tcp", "local.", nil, UInt16(28471).bigEndian,
                                       TXTRecordGetLength(&txt), TXTRecordGetBytesPtr(&txt), { _, _, _, _, _, _, _ in }, nil))
            return q
        }
        let name = "t-" + UUID().uuidString.prefix(8)
        var one: Query? = announce(name, "pair")
        let other = announce(name + "x", "something else")
        await until("the announcement") { refused || !seen.isEmpty }
        if refused { throw XCTSkip("macOS keeps this program out of the local network") }
        XCTAssertEqual(Set(seen.map(\.mode)), [.pair])
        XCTAssertTrue(seen.allSatisfy { $0.name == name && $0.addr.hasSuffix(":28471") }, "\(seen)")
        XCTAssertEqual(Set(seen.map(\.addr)).count, seen.count)
        _ = one
        one = nil
        await until("its end") { seen.isEmpty }
        withExtendedLifetime(other) {}
    }

    func testTheSealedFile() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("cdv-" + UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: folder) }
        let file = folder.appendingPathComponent("a/this-mac"), vault = SealedFile(file: file)
        XCTAssertNil(try vault.load())
        var s = Saved.fresh()
        try vault.save(s)
        XCTAssertEqual(try vault.load(), s)
        s.devices = [Device(key: "k", name: "거실 태블릿", addr: "1.2.3.4:5", added: Date(timeIntervalSince1970: 1_800_000_000))]
        try vault.save(s)
        XCTAssertEqual(try SealedFile(file: file).load(), s)
        let raw = String(decoding: try Data(contentsOf: file), as: UTF8.self)
        try XCTSkipUnless(SecureEnclave.isAvailable, "nothing to seal with")
        for secret in [s.seed.base64EncodedString(), try JSONEncoder().encode(s).base64EncodedString().prefix(40).description, "태블릿"] { XCTAssertFalse(raw.contains(secret)) }
        let rights = { try FileManager.default.attributesOfItem(atPath: $0)[.posixPermissions] as? Int }
        XCTAssertEqual(try rights(file.path), 0o600)
        XCTAssertEqual(try rights(file.deletingLastPathComponent().path), 0o700)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: file.deletingLastPathComponent().path), ["this-mac"])
        // Damaged, or from another Mac: an error and never an empty start. Written anew, it can be read again.
        var box = try JSONSerialization.jsonObject(with: Data(contentsOf: file)) as! [String: Any]
        var wrapped = Data(base64Encoded: box["key"] as! String)!
        wrapped[wrapped.count / 2] ^= 1
        box["key"] = wrapped.base64EncodedString()
        for broken in [Data("{}".utf8), Data(), try JSONSerialization.data(withJSONObject: box)] {
            try broken.write(to: file)
            XCTAssertThrowsError(try vault.load())
        }
        try vault.save(s)
        XCTAssertEqual(try vault.load(), s)
    }

    func testWhatIsSavedCanBeReadLater() throws {
        var d = Device(key: "k", name: "거실 태블릿", addr: "1.2.3.4:5", added: Date(timeIntervalSince1970: 1_800_000_000))
        d.once = true
        let s = Saved(seed: Data(repeating: 7, count: 32), devices: [d], chosen: "k")
        let raw = try JSONEncoder().encode(s)
        XCTAssertFalse(String(decoding: raw, as: UTF8.self).contains("once"))
        var back = try JSONDecoder().decode(Saved.self, from: raw)
        XCTAssertFalse(back.devices[0].once)
        back.devices[0].once = true
        XCTAssertEqual(back, s)
        // A later version may add something.
        let more = #"{"seed":"\#(Data(repeating: 7, count: 32).base64EncodedString())","devices":[],"new":1}"#
        XCTAssertEqual(try JSONDecoder().decode(Saved.self, from: Data(more.utf8)).devices, [])
    }
}
