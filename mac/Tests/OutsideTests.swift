import XCTest
@testable import CoredoitMac

private let there = "100.64.0.7:28471", page = "https://login.tailscale.com/a/abc"

/// Turning on the way to a device in another network. The engine that really makes it has tests of its own.
@MainActor final class OutsideTests: XCTestCase {
    private var pages: [String] = []

    private func stand() -> Stand {
        let s = Stand(self)
        begin(s)
        s.pair()
        s.device("connected", a)
        return s
    }
    private func begin(_ s: Stand) {
        s.model.outside.browse = { self.pages.append($0.absoluteString) }
        s.model.outside.beat = .milliseconds(10)
        s.model.start()
    }
    private func mac(_ s: Stand, _ state: String, account: String = "me@example.com", own: Bool = false, url: String = "", expires: Int64 = 0) {
        s.engine.tell("outside") { $0.state = state; $0.account = state == "on" ? account : ""; $0.own = own; $0.url = url; $0.expires = expires }
    }
    private func device(_ s: Stand, _ state: String, account: String = "me@example.com", url: String = "", addr: String = "", code: String = "", expires: Int64 = 0) {
        s.engine.tell("device_outside") { $0.state = state; $0.account = account; $0.url = url; $0.addr = addr; $0.code = code; $0.expires = expires }
    }
    private func routes(_ s: Stand) -> [String] { s.engine.all("device").last?.routes?.map(\.addr) ?? [] }
    private func on(_ s: Stand) {
        s.model.outside.turnOn()
        mac(s, "on")
        device(s, "on", addr: there)
        s.engine.tell("tried_outside")
        XCTAssertTrue(s.model.outside.on)
    }

    func testOnceAtHomeAndThenAnywhere() async {
        let s = stand(), o = s.model.outside
        XCTAssertEqual(s.engine.all("outside"), [], "nothing about Tailscale before the owner wants it")
        XCTAssertTrue(s.model.askable)
        o.turnOn()
        XCTAssertEqual(s.engine.all("outside").last?.on, true)
        XCTAssertEqual(s.engine.all("ask_outside"), [], "this Mac first")
        mac(s, "on")
        XCTAssertEqual(s.engine.all("ask_outside").map(\.on), [true])
        device(s, "starting", account: "")
        XCTAssertEqual(o.step, .device)
        await until("asked again") { s.engine.all("ask_outside").count > 2 }
        XCTAssertNil(s.engine.all("ask_outside").last?.on, "it is turned on once")
        device(s, "login", account: "", url: page)
        device(s, "login", account: "", url: page)
        XCTAssertEqual(o.step, .login)
        XCTAssertEqual(pages, [page], "opened once")
        XCTAssertNil(s.model.device?.outside)
        device(s, "on", addr: there)
        XCTAssertEqual(o.step, .trying)
        XCTAssertEqual(routes(s), [a, there], "the way at home comes first")
        XCTAssertFalse(o.on, "not before it works")
        s.engine.tell("tried_outside") { $0.state = "unreachable"; $0.code = "silent" }
        await until("tried again") { s.engine.all("try_outside").count > 1 }
        s.engine.tell("tried_outside")
        XCTAssertTrue(o.on)
        XCTAssertEqual(o.step, .idle)
        XCTAssertEqual(s.vault.saved?.devices.first?.outside, there)

        // Away from home, after the app was started again.
        s.renew()
        begin(s)
        XCTAssertEqual(s.engine.all("outside").last?.on, true)
        XCTAssertEqual(routes(s), [a, there])
        s.engine.tell("device") { $0.state = "connected"; $0.route = "outside"; $0.outside = there }
        s.engine.tell("used") { $0.bytes = 1_250_000 }
        XCTAssertEqual(s.model.advice.title, "밖에서 연결됨")
        XCTAssertTrue(s.model.advice.text.contains("1.2MB") || s.model.advice.text.contains("1.3MB"), s.model.advice.text)
        XCTAssertEqual(s.vault.saved?.devices.first?.addr, a, "where it is at home is not forgotten")
        XCTAssertFalse(s.model.near)
        XCTAssertEqual(s.engine.all("ask_outside").count, 1, "once, for the end of the login")

        // Turned off here: nothing goes there any more, and turning it on again needs no way home.
        s.model.outside.turnOff()
        XCTAssertEqual(routes(s), [a])
        XCTAssertEqual(s.engine.all("outside").last?.on, false)
        XCTAssertTrue(s.model.askable)
        s.renew()
        begin(s)
        XCTAssertEqual(s.engine.all("outside"), [])
        XCTAssertEqual(routes(s), [a])
    }

    func testWhatStandsInTheWay() {
        for (state, problem) in [("tailscale_off", Outside.Problem.tailscaleOff), ("logged_out", .macLogin), ("no_tailscale", .mac), ("failed", .mac)] {
            let s = stand()
            s.model.outside.turnOn()
            mac(s, state)
            XCTAssertEqual(s.model.outside.step, .failed(problem))
            XCTAssertEqual(s.engine.all("outside").last?.on, false, "half of it is of no use")
            XCTAssertEqual(s.engine.all("ask_outside"), [])
        }
        for (answer, problem) in [("off", Outside.Problem.device), ("failed", .device)] {
            let s = stand()
            s.model.outside.turnOn()
            mac(s, "on")
            device(s, answer)
            XCTAssertEqual(s.model.outside.step, .failed(problem))
        }
        let old = stand()
        old.model.outside.turnOn()
        mac(old, "on")
        device(old, "", code: "update_device")
        XCTAssertEqual(old.model.outside.step, .failed(.updateDevice))

        let gone = stand()
        gone.model.outside.turnOn()
        mac(gone, "on")
        for _ in 0..<5 { device(gone, "", code: "unreachable") }
        XCTAssertEqual(gone.model.outside.step, .device, "it may come back")
        device(gone, "", code: "unreachable")
        XCTAssertEqual(gone.model.outside.step, .failed(.away))
    }

    func testTwoAccounts() {
        let s = stand(), o = s.model.outside
        o.turnOn()
        mac(s, "on")
        device(s, "on", account: "other@example.com", addr: there, expires: 1000)
        XCTAssertEqual(o.step, .failed(.accounts(mac: "me@example.com", device: "other@example.com")))
        XCTAssertTrue(o.words.contains("me@example.com") && o.words.contains("other@example.com"))
        XCTAssertNil(s.model.device?.outside)
        // The device logs in again; its old place answers until then and is not taken for the new one.
        o.renewDevice()
        mac(s, "on")
        XCTAssertEqual(s.engine.all("ask_outside").last?.renew, true)
        device(s, "on", account: "other@example.com", addr: there, expires: 1000)
        XCTAssertEqual(o.step, .device)
        device(s, "on", account: "other@example.com", url: page, addr: there, expires: 1000)
        XCTAssertEqual(o.step, .login)
        XCTAssertEqual(pages, [page])
        device(s, "on", addr: "100.64.0.9:28471", expires: 2000)
        XCTAssertEqual(o.step, .trying)
        s.engine.tell("tried_outside")
        XCTAssertTrue(o.on)
        XCTAssertEqual(s.model.device?.outside, "100.64.0.9:28471")
    }

    func testAMacWithoutTailscale() {
        let s = stand(), o = s.model.outside
        o.turnOn()
        XCTAssertEqual(s.engine.all("outside").last?.folder, s.folder.appendingPathComponent("tailnet").path)
        mac(s, "starting", own: true)
        mac(s, "login", own: true, url: page)
        XCTAssertEqual(o.step, .login)
        XCTAssertEqual(pages, [page])
        XCTAssertEqual(s.engine.all("ask_outside"), [])
        mac(s, "on", own: true)
        XCTAssertEqual(s.engine.all("ask_outside").count, 1)
        // The device has a page of its own.
        device(s, "login", account: "", url: page + "2")
        XCTAssertEqual(pages, [page, page + "2"])

        // Its login ends later, while nobody is asked for anything: said here, and opened only when the owner wants it.
        device(s, "on", addr: there)
        s.engine.tell("tried_outside")
        XCTAssertNil(o.page)
        s.renew()
        begin(s)
        mac(s, "login", own: true, url: page + "3")
        XCTAssertEqual(pages.count, 2)
        s.model.outside.openAgain()
        XCTAssertEqual(pages.last, page + "3")
        mac(s, "on", own: true)
        XCTAssertNil(s.model.outside.page)
        s.model.outside.renewMac()
        mac(s, "on", own: true, url: page + "4")
        XCTAssertEqual(pages.last, page + "4")
    }

    func testADeviceCannotFillTheBrowser() {
        let s = stand(), o = s.model.outside
        o.turnOn()
        mac(s, "on")
        for i in 0..<20 { device(s, "login", account: "", url: page + "\(i)") }
        XCTAssertEqual(pages, [page + "0"])
        XCTAssertTrue(o.words.contains("coredoit-use"))
        o.openAgain()
        XCTAssertEqual(pages, [page + "0", page + "19"], "the page of now, when the owner asks")
        device(s, "on", addr: there)
        XCTAssertNil(o.page)
    }

    func testOnlyALoginPageIsOpened() {
        let s = stand()
        s.model.outside.turnOn()
        mac(s, "on")
        for bad in ["http://login.tailscale.com/a/1", "https://login.tailscale.com.example.org/a/1", "file:///etc/hosts", "https://example.org/login.tailscale.com"] {
            device(s, "login", account: "", url: bad)
        }
        XCTAssertEqual(pages, [])
    }

    func testTheOwnerDecidesOnTheDevice() {
        let s = stand(), o = s.model.outside
        on(s)
        s.engine.tell("device") { $0.state = "connected"; $0.route = "wifi " + a; $0.outside = "off" }
        XCTAssertNil(s.model.device?.outside, "turned off on the device")
        XCTAssertEqual(routes(s), [a])
        XCTAssertEqual(o.device.state, "off")
        XCTAssertTrue(o.on)
        s.engine.tell("device") { $0.state = "connected"; $0.route = "wifi " + a; $0.outside = there }
        XCTAssertEqual(routes(s), [a, there], "and on again")
        s.engine.tell("device") { $0.state = "connected"; $0.route = "wifi " + a; $0.outside = "login" }
        XCTAssertEqual(o.device.state, "login")
        XCTAssertEqual(s.model.device?.outside, there, "it may come back there")
        s.engine.tell("device") { $0.state = "connected"; $0.route = "wifi " + a }
        XCTAssertEqual(s.model.device?.outside, there, "not known yet is not off")
    }

    func testCancelAndAnotherDevice() async {
        let s = stand(), o = s.model.outside
        o.turnOn()
        mac(s, "on")
        o.cancel()
        XCTAssertEqual(o.step, .idle)
        XCTAssertFalse(o.on)
        let asked = s.engine.all("ask_outside").count
        try? await Task.sleep(for: .milliseconds(60))
        XCTAssertEqual(s.engine.all("ask_outside").count, asked)
        device(s, "on", addr: there)
        XCTAssertNil(s.model.device?.outside, "an answer that comes too late changes nothing")
        XCTAssertEqual(o.step, .idle)

        on(s)
        s.paired("", key: "k2", name: "새 기기")
        s.model.addDevice()
        s.see((b, .pair))
        s.looked(b)
        s.model.type("111111")
        s.paired("", key: "k2", name: "새 기기")
        XCTAssertEqual(routes(s).contains(there), false, "an address belongs to one device")
        s.model.choose("k1")
        XCTAssertTrue(routes(s).contains(there))
    }

    func testLoginsThatEnd() {
        let s = stand(), o = s.model.outside
        on(s)
        let day = Int64(Date().timeIntervalSince1970) + 86_400
        XCTAssertNil(o.ending())
        mac(s, "on", expires: day + 30 * 86_400)
        device(s, "on", addr: there, expires: day + 20 * 86_400)
        XCTAssertNil(o.ending())
        mac(s, "on", expires: day)
        XCTAssertEqual(o.ending()?.mac, true)
        device(s, "on", addr: there, expires: day)
        XCTAssertEqual(o.ending()?.mac, false)
        o.renewDevice()
        XCTAssertEqual(s.engine.all("ask_outside").last?.renew, true)
        XCTAssertTrue(o.on, "the old login goes on meanwhile")
        o.cancel()
        XCTAssertTrue(o.on)
        // Mac's own login ends while it is used.
        for (code, title) in [("tailscale_off", "이 Mac의 Tailscale이 꺼져 있습니다"), ("logged_out", "이 Mac의 Tailscale에 로그인하세요"), ("other_account", "기기가 이 Mac의 Tailscale에 없습니다"),
                              ("login_over", "기기의 Tailscale 로그인이 끝났습니다"), ("silent", "세션을 기다리는 중")] {
            s.engine.tell("device") { $0.state = "unreachable"; $0.code = code }
            XCTAssertEqual(s.model.advice.title, title)
        }
    }

    func testLookedForNowAndThen() {
        let s = stand()
        s.engine.tell("device") { $0.state = "unreachable" }
        s.see()
        func checks(_ ticks: Int) -> Int {
            let before = s.engine.all("check").count
            for _ in 0..<ticks { s.model.tick(visible: false) }
            return s.engine.all("check").count - before
        }
        XCTAssertEqual(checks(8), 0)
        on(s)
        XCTAssertEqual(checks(8), 2)
    }

    func testAnAnnouncedDeviceIsAskedAgainSoon() async {
        let s = stand()
        s.model.pause = .milliseconds(5)
        s.see()
        s.engine.tell("device") { $0.state = "unreachable" }
        let quiet = s.engine.all("check").count
        try? await Task.sleep(for: .milliseconds(50))
        XCTAssertEqual(s.engine.all("check").count, quiet)
        s.see((a, .session))
        let before = s.engine.all("check").count
        s.engine.tell("device") { $0.state = "unreachable" }
        s.engine.tell("device") { $0.state = "unreachable" }
        try? await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(s.engine.all("check").count, before + 5, "a few times")
    }

    func testTheOfferIsMadeOnce() {
        let s = stand()
        XCTAssertFalse(s.model.outside.later)
        s.model.outside.notNow()
        s.renew()
        XCTAssertTrue(s.model.outside.later)
    }
}
