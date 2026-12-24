import XCTest
@testable import CoredoitMac

@MainActor final class NumberTests: XCTestCase {
    func testAWholeNumberGoesOnceToTheOneDevice() {
        let s = Stand(self)
        s.model.start()
        XCTAssertEqual(s.model.page, .number)
        s.model.type("48")
        s.model.type("482 913 7") // pasted with a space, and more than it takes
        XCTAssertEqual(s.model.pin, "482913")
        XCTAssertTrue(s.engine.all("pair").isEmpty, "nothing is there yet")
        s.see((a, .pair))
        XCTAssertEqual(s.engine.all("look").map(\.addr), [a])
        XCTAssertTrue(s.engine.all("pair").isEmpty, "an announcement is no proof")
        s.looked(a)
        XCTAssertEqual(s.engine.all("pair").map(\.pin), ["482913"])
        XCTAssertEqual(s.engine.all("pair").first?.name, "서재 Mac")
        XCTAssertEqual(s.model.pin, "", "used up")
        // Whatever happens now, it does not go out again.
        s.model.type("111111")
        s.see((a, .pair), (b, .pair))
        s.looked(b)
        s.looked(a)
        s.model.pick(b)
        XCTAssertEqual(s.engine.all("pair").count, 1)
        s.paired("")
        XCTAssertEqual(s.model.device?.name, "거실 태블릿")
        XCTAssertEqual(s.vault.saved?.devices.map(\.key), ["k1"])
        XCTAssertEqual(s.model.page, .programs)
        XCTAssertEqual(s.engine.all("device").last?.key, "k1")
        XCTAssertEqual(s.engine.all("pair").count, 1)
    }

    func testSeveralDevicesWaitForAChoice() {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair), (b, .pair), ("192.168.0.7:28471", .session))
        XCTAssertEqual(Set(s.engine.all("look").map(\.addr)), [a, b])
        s.looked(a); s.looked(b)
        s.model.type("482913")
        XCTAssertTrue(s.engine.all("pair").isEmpty)
        XCTAssertTrue(s.model.search.contains("여러 대"))
        s.model.pick(b)
        XCTAssertEqual(s.engine.all("pair").map(\.addr), [b])
    }

    /// The number was meant for the chosen one. Another device that happens to be left does not get it.
    func testNoOtherDeviceTakesThePlaceOfTheChosenOne() {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair), (b, .pair)); s.looked(a); s.looked(b)
        s.model.pick(b)
        s.model.type("48291")
        s.see((a, .pair))
        XCTAssertEqual(s.model.pin, "")
        XCTAssertNil(s.model.picked)
        s.see((a, .pair), (b, .pair)); s.looked(b)
        s.model.pick(b)
        s.looked(b, "away")
        s.model.type("482913")
        XCTAssertTrue(s.engine.all("pair").isEmpty)
        XCTAssertEqual(s.model.choice.map(\.addr), [a], "it can still be chosen")
        s.looked(b)
        XCTAssertEqual(s.engine.all("pair").map(\.addr), [b])
        s.paired("closed")
        // The same with an address by hand.
        XCTAssertTrue(s.model.typeAddress("10.0.0.7"))
        s.looked("10.0.0.7:28471", "away")
        s.see((a, .pair)); s.looked(a)
        s.model.type("111111")
        XCTAssertEqual(s.engine.all("pair").count, 1)
        XCTAssertTrue(s.model.search.contains("10.0.0.7"))
        s.model.pick(a)
        XCTAssertEqual(s.engine.all("pair").map(\.addr), [b, a])
    }

    func testOnlyLooksWhileADeviceIsToBeAdded() {
        let s = Stand(self)
        s.model.start()
        s.pair()
        let looks = s.engine.all("look").count
        s.see((b, .pair))
        s.looked(b, "away")
        XCTAssertEqual(s.engine.all("look").count, looks)
        s.model.addDevice()
        XCTAssertEqual(s.engine.all("look").dropFirst(looks).map(\.addr), [b])
    }

    func testThreeWrongNumbersStop() {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair)); s.looked(a)
        for left in [2, 1, 0] {
            s.model.type("111111")
            s.paired("pin", left: left)
            XCTAssertNotNil(s.model.pinWarning)
        }
        XCTAssertEqual(s.model.pairing, .stopped)
        s.model.type("222222")
        s.looked(a)
        XCTAssertEqual(s.engine.all("pair").count, 3)
        s.model.resume()
        s.model.type("222222")
        XCTAssertEqual(s.engine.all("pair").count, 4)
        s.paired("pin", left: 2)
        XCTAssertEqual(s.model.pairing, .failed(.wrong(left: 2)))
    }

    func testEveryFailureSaysWhatHelpsAndKeepsNothing() {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair)); s.looked(a)
        var seen = Set<String>()
        for code in ["pin", "closed", "full", "device", "unsure", "away", "broken", "busy", "update_device", "update_computer"] {
            s.model.type("111111")
            s.paired(code, left: 1)
            s.looked(a)
            XCTAssertEqual(s.model.pin, "")
            seen.insert(s.model.pinTrouble ?? "")
            XCTAssertTrue(s.model.devices.isEmpty)
        }
        XCTAssertEqual(seen.count, 9, "busy reads like broken")
        XCTAssertFalse(seen.contains(""))
        XCTAssertEqual(s.engine.all("pair").count, 10)
    }

    func testAnAddressByHand() {
        for (text, want) in ["192.168.0.5": "192.168.0.5:28471", " 10.0.0.1:400 ": "10.0.0.1:400", "192.168.0": nil, "192.168.0.256": nil,
                             "a.b.c.d": nil, "1.2.3.4:": nil, "1.2.3.4:0": nil, "1.2.3.4:5:6": nil, "": nil, "1..2.3": nil] as [String: String?] {
            XCTAssertEqual(Model.address(text), want, text)
        }
        let s = Stand(self)
        s.model.start()
        XCTAssertFalse(s.model.typeAddress("집"))
        XCTAssertTrue(s.model.typeAddress("192.168.0.148"))
        s.model.type("482913")
        s.looked(a, "away")
        XCTAssertTrue(s.engine.all("pair").isEmpty)
        XCTAssertTrue(s.model.typeAddress("192.168.0.148"))
        s.see() // an address typed by hand does not depend on announcements
        s.looked(a)
        XCTAssertEqual(s.engine.all("pair").map(\.addr), [a])
    }

    func testAnOldAnnouncementIsNoDevice() {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair), (b, .pair))
        s.looked(a)
        s.looked(b, "away")
        s.model.type("482913")
        XCTAssertEqual(s.engine.all("pair").map(\.addr), [a])
    }

    func testTheMacCannotKeepTheDevice() {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair)); s.looked(a)
        s.model.type("482913")
        s.vault.broken = true
        s.paired("")
        XCTAssertEqual(s.model.pairing, .failed(.notKept))
        XCTAssertTrue(s.model.devices.isEmpty)
    }

    func testOnlyThisOnce() {
        let s = Stand(self)
        s.model.start()
        s.pair(once: true)
        XCTAssertEqual(s.model.devices.count, 1)
        XCTAssertEqual(s.vault.saved?.devices.count, 0)
        s.device("connected", a)
        XCTAssertEqual(s.vault.saved?.devices.count, 0)
        s.model.next(); s.model.next()
        s.device("not_saved")
        XCTAssertTrue(s.model.devices.isEmpty)
        XCTAssertEqual(s.model.parted, "거실 태블릿")
        XCTAssertEqual(s.model.page, .number)
        XCTAssertNil(s.engine.all("device").last?.key)
    }

    func testAnEngineThatDiesWhileChecking() async {
        let s = Stand(self)
        s.model.start()
        s.see((a, .pair)); s.looked(a)
        s.model.type("482913")
        s.engine.ended?()
        XCTAssertEqual(s.model.pairing, .failed(.broken))
        await until("a new engine") { s.engine.starts == 2 }
        XCTAssertEqual(s.engine.all("pair").count, 1)
        s.looked(a)
        s.model.type("482913")
        XCTAssertEqual(s.engine.all("pair").count, 2)
    }
}
