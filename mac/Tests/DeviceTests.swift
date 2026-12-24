import XCTest
@testable import CoredoitMac

@MainActor final class DeviceTests: XCTestCase {
    func testTheKeyIsMadeOnceAndNeverReplaced() {
        let s = Stand(self)
        s.model.start()
        let seed = s.vault.saved!.seed
        XCTAssertEqual(seed.count, 32)
        let sent = s.engine.all("start").first!.seed!
        XCTAssertNil(sent.rangeOfCharacter(from: CharacterSet(charactersIn: "+/=")))
        XCTAssertEqual(sent.count, 43)
        s.renew()
        s.model.start()
        XCTAssertEqual(s.vault.saved!.seed, seed)
        // What cannot be read is not empty.
        s.renew()
        s.vault.broken = true
        let writes = s.vault.writes
        s.model.start()
        XCTAssertEqual(s.model.fault, .locked)
        XCTAssertTrue(s.engine.all("start").isEmpty)
        s.vault.broken = false
        XCTAssertEqual(s.vault.writes, writes)
        s.model.open()
        XCTAssertNil(s.model.fault)
        XCTAssertEqual(s.engine.all("start").first!.seed, sent)
        s.model.startOver()
        XCTAssertEqual(s.vault.saved!.seed, seed, "only for what cannot be read")
        // Given up by the owner, and only then.
        s.renew()
        s.vault.broken = true
        s.model.start()
        s.model.startOver()
        XCTAssertEqual(s.model.fault, .locked, "it could not be written either")
        s.vault.broken = false
        s.model.startOver()
        XCTAssertNil(s.model.fault)
        XCTAssertNotEqual(s.vault.saved!.seed, seed)
        XCTAssertEqual(s.model.page, .number)
    }

    func testWhereTheDeviceIs() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        s.see()
        XCTAssertEqual(s.engine.all("device").last?.routes?.map(\.addr), [a], "where it was last")
        s.see((b, .session), ("192.168.0.3:28471", .pair))
        XCTAssertEqual(s.engine.all("device").last?.routes?.map(\.addr), [b, a])
        s.device("connected", b)
        XCTAssertEqual(s.model.link, .connected)
        XCTAssertEqual(s.vault.saved?.devices.first?.addr, b)
        let before = s.engine.all("device").count, checks = s.engine.all("check").count
        s.see((b, .session))
        XCTAssertEqual(s.engine.all("device").count, before + 1)
        s.see((b, .session))
        XCTAssertEqual(s.engine.all("device").count, before + 1, "told once")
        XCTAssertGreaterThan(s.engine.all("check").count, checks)
    }

    func testManyAnnouncementsDoNotHideTheDevice() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        let many = (1...30).map { ("192.168.0.\($0 + 200 > 254 ? $0 : $0 + 200):28471", Found.Mode.session) }
        s.finder.changed?(many.map { Found(name: $0.0, addr: $0.0, mode: $0.1) })
        XCTAssertEqual(s.engine.all("device").last?.routes?.count, 8)
        XCTAssertEqual(s.engine.all("device").last?.routes?.last?.addr, a)
        s.finder.changed?(many.map { Found(name: $0.0, addr: $0.0, mode: $0.1) } + [Found(name: "it", addr: a, mode: .session)])
        XCTAssertEqual(s.engine.all("device").last?.routes?.first?.addr, a)
        XCTAssertEqual(s.engine.all("device").last?.routes?.count, 8)
    }

    func testTwoDevices() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        s.model.next(); s.model.next()
        XCTAssertEqual(s.model.page, .home)
        s.device("connected", a)
        s.model.addDevice()
        XCTAssertEqual(s.model.page, .number)
        s.model.back()
        XCTAssertEqual(s.model.page, .home)
        s.model.addDevice()
        s.see((b, .pair)); s.looked(b)
        s.model.type("000111")
        s.paired("", key: "k2", name: "서재 폰")
        XCTAssertEqual(s.model.page, .home, "not through the first steps again")
        XCTAssertEqual(s.model.device?.key, "k2")
        XCTAssertEqual(s.model.link, .looking)
        s.model.choose("k1")
        XCTAssertEqual(s.engine.all("device").last?.key, "k1")
        s.renew()
        s.model.start()
        XCTAssertEqual(s.model.device?.key, "k1")
        XCTAssertEqual(s.model.page, .home)
        s.model.forget("k1")
        XCTAssertEqual(s.model.device?.key, "k2")
        s.model.forget("k2")
        XCTAssertEqual(s.model.page, .number)
        XCTAssertEqual(s.vault.saved?.devices, [])
        XCTAssertNotNil(s.vault.saved?.seed)
    }

    func testTheSameDeviceAgainIsOneEntry() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        s.model.addDevice()
        s.looked(a)
        s.model.type("482913")
        s.paired("", name: "새 이름")
        XCTAssertEqual(s.model.devices.map(\.name), ["새 이름"])
    }

    func testTurnedOffStaysOff() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        s.device("connected", a)
        s.model.setOff(true)
        XCTAssertEqual(s.engine.all("turn").last?.off, true)
        XCTAssertEqual(s.model.advice.help, .turnOn)
        XCTAssertEqual(s.model.symbol, "iphone.gen3.slash")
        s.renew()
        s.model.start()
        XCTAssertEqual(s.engine.all("turn").map(\.off), [true], "before anything about the device")
        XCTAssertLessThan(s.engine.orders.firstIndex { $0.op == "turn" }!, s.engine.orders.firstIndex { $0.op == "device" }!)
        s.model.setOff(false)
        XCTAssertEqual(s.engine.all("turn").last?.off, false)
    }

    func testEveryStateHasItsWords() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        var titles = Set<String>()
        for state in ["connected", "no_session", "held", "not_saved", "wrong_device", "update_device", "update_computer", "unreachable"] {
            s.device(state)
            titles.insert(s.model.advice.title)
        }
        XCTAssertEqual(titles.count, 7, "no session and out of reach ask for the same thing")
        s.see((a, .session))
        XCTAssertEqual(s.model.advice.help, .localNetwork, "announced and still out of reach")
        s.finder.refused?(true)
        XCTAssertTrue(s.model.advice.title.contains("로컬 네트워크"))
        s.finder.refused?(false)
        s.device("not_saved")
        XCTAssertEqual(s.model.devices.count, 1, "only the owner removes a saved device")
        XCTAssertEqual(s.model.page, .programs)
        for fault in [Model.Fault.locked, .otherCopy, .engine, .folder] { XCTAssertFalse(fault.words.text.isEmpty) }
    }

    func testTwoAIs() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        s.engine.tell("clients") { $0.clients = [.init(id: "1", name: "claude-code"), .init(id: "2", name: "claude-code"), .init(id: "3", name: "Other")]; $0.holder = "2" }
        s.device("connected", a)
        XCTAssertTrue(s.model.advice.text.contains("claude-code 2"))
        s.model.handOver("3")
        XCTAssertEqual(s.engine.all("hand_over").map(\.to), ["3"])
        s.engine.ended?()
        XCTAssertEqual(s.model.holder, "")
    }

    func testAnotherCopyRunsAlready() async {
        let s = Stand(self)
        s.engine.answers = false
        s.model.start()
        s.engine.tell("error") { $0.code = "running" }
        s.engine.ended?()
        XCTAssertEqual(s.model.fault, .otherCopy)
        try? await Task.sleep(for: .milliseconds(1300))
        XCTAssertEqual(s.engine.starts, 1, "does not fight for the socket")
        s.engine.answers = true
        s.model.open()
        XCTAssertNil(s.model.fault)
        XCTAssertEqual(s.engine.starts, 2)
    }

    func testAnAICallsForTheOwner() {
        let s = Stand(self)
        var calls = 0
        s.model.wanted = { calls += 1 }
        s.model.start()
        s.engine.tell("wanted")
        XCTAssertEqual(calls, 1)
    }
}
