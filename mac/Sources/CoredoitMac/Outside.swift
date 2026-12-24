import Foundation
import Observation

/// Reaching a saved device that is in another network, through the owner's Tailscale. The engine makes the connection and
/// the device decides who gets in; this leads the owner through turning it on, once, while both are at home.
@MainActor @Observable public final class Outside {
    public enum Problem: Equatable { case tailscaleOff, macLogin, mac, accounts(mac: String, device: String), device, updateDevice, away, silent, time }
    public enum Step: Equatable { case idle, mac, device, login, approval, trying, failed(Problem) }
    /// Where this Mac or the device stands in Tailscale.
    public struct Place: Equatable {
        public var state = ""
        public var account = ""
        public var expires: Date?
        /// Why the device cannot be reached from this Mac.
        public var code = ""
        /// Not the Tailscale app of this Mac, but a place of this app's own.
        public var own = false
        init() {}
        init(_ n: News) {
            state = n.state; account = n.account; code = n.code; own = n.own
            expires = n.expires > 0 ? Date(timeIntervalSince1970: TimeInterval(n.expires)) : nil
        }
    }

    public private(set) var on: Bool
    /// The owner has seen what this is for and did not want it then.
    public private(set) var later: Bool
    public private(set) var step = Step.idle
    public private(set) var mac = Place()
    public private(set) var device = Place()
    /// Bytes over this way since the device's session began. Mobile data may cost the owner money.
    public private(set) var used: Int64 = 0

    /// Where the owner logs in now. Opened by itself once each time something was turned on, and by a button after that:
    /// what comes from a device must not fill the browser with pages.
    public private(set) var page: URL?
    /// Opens a page in the owner's browser.
    @ObservationIgnored public var browse: ((URL) -> Void)?
    @ObservationIgnored var send: ((Order) -> Void)?
    /// A new address of the device, or nil where the owner turned it off there.
    @ObservationIgnored var moved: ((String?) -> Void)?
    /// The way is used, or not any more.
    @ObservationIgnored var turned: (() -> Void)?
    @ObservationIgnored var beat = Duration.seconds(2)
    @ObservationIgnored private let preferences: UserDefaults
    @ObservationIgnored private let folder: String
    @ObservationIgnored private var opened = true
    @ObservationIgnored private var misses = 0
    @ObservationIgnored private var began = Date.distantPast
    @ObservationIgnored private var asked = Date.distantPast
    @ObservationIgnored private var beating: Task<Void, Never>?
    /// Tailscale on this Mac is ready, so the rest is about the device.
    @ObservationIgnored private(set) var macDone = false
    /// The device gets a new login although it has one, which ends then.
    @ObservationIgnored private var renews = false
    @ObservationIgnored private var before: Date?

    init(preferences: UserDefaults, folder: String) {
        self.preferences = preferences
        self.folder = folder
        on = preferences.bool(forKey: "outside")
        later = preferences.bool(forKey: "outsideLater")
    }

    public var working: Bool {
        switch step {
        case .idle, .failed: false
        default: true
        }
    }

    /// Both logins are for the same network, as far as is known.
    public var sameAccount: Bool { mac.account.isEmpty || device.account.isEmpty || mac.account == device.account }

    /// This Mac still has a place of its own that nothing uses.
    public var left: Bool { !on && !working && !folder.isEmpty && FileManager.default.fileExists(atPath: folder) }

    /// The next login to end, if that is soon.
    public func ending(_ now: Date = Date()) -> (mac: Bool, at: Date)? {
        let soon = now.addingTimeInterval(14 * 86_400)
        if let at = device.expires, at < soon { return (false, at) }
        if let at = mac.expires, at < soon { return (true, at) }
        return nil
    }

    // MARK: What the owner does

    public func turnOn() {
        guard !working else { return }
        renews = false
        begin()
    }

    public func turnOff() {
        stop(.idle)
        on = false
        preferences.set(false, forKey: "outside")
        turn(false)
        turned?()
    }

    public func cancel() { if on { stop(.idle) } else { turnOff() } }

    public func notNow() {
        later = true
        preferences.set(true, forKey: "outsideLater")
    }

    /// Logs the device in again, before or after its login has ended, or for another account.
    public func renewDevice() {
        guard !working else { return }
        renews = device.state == "on"
        before = device.expires
        begin()
    }

    public func renewMac() {
        var order = Order("outside")
        order.renew = true
        opened = false
        send?(order)
    }

    /// This Mac gives up its own place.
    public func forgetPlace() {
        var order = Order("forget_outside")
        order.folder = folder
        send?(order)
    }

    // MARK: How it goes

    /// The engine has started, and knows nothing yet.
    func ready() {
        mac = Place()
        page = nil
        if working { stop(.failed(.time)) }
        if on { turn(true) }
    }

    private func turn(_ value: Bool) {
        var order = Order("outside")
        order.on = value
        order.folder = folder
        send?(order)
    }

    private func ask(_ fill: (inout Order) -> Void = { _ in }) {
        var order = Order("ask_outside")
        fill(&order)
        asked = Date()
        send?(order)
    }

    private func begin() {
        opened = false
        page = nil
        macDone = false
        enter(.mac)
        if on, mac.state == "on" { askDevice() } else { turn(true) }
        beating?.cancel()
        beating = Task { [weak self] in
            while !Task.isCancelled {
                guard let beat = self?.beat else { return }
                try? await Task.sleep(for: beat)
                guard !Task.isCancelled, let self else { return }
                self.goOn()
            }
        }
    }

    private func enter(_ next: Step) {
        guard step != next else { return }
        step = next
        misses = 0
        began = Date()
    }

    private func stop(_ last: Step) {
        beating?.cancel()
        beating = nil
        page = nil
        opened = true
        step = last
    }

    private func fail(_ why: Problem) {
        stop(.failed(why))
        // Half of it is of no use, and Tailscale is asked for nothing then.
        if !on { turn(false); turned?() }
    }

    private func goOn() {
        // A person who logs in may need a while; a program does not.
        if Date().timeIntervalSince(began) > (step == .login || step == .approval ? 600 : 90) { return fail(.time) }
        if step == .trying { if misses > 0 { send?(Order("try_outside")) } } else if macDone { ask() } else if mac.state == "on" { askDevice() }
    }

    private func askDevice() {
        macDone = true
        opened = false
        page = nil
        enter(.device)
        ask { if renews { $0.renew = true } else { $0.on = true } }
    }

    private func open(_ text: String) {
        guard let url = URL(string: text), url.scheme == "https", url.host() == "login.tailscale.com" || url.host() == "controlplane.tailscale.com" else { return }
        page = url
        if opened { return }
        opened = true
        browse?(url)
    }

    /// The owner has closed the page, or did not see it.
    public func openAgain() { if let page { browse?(page) } }

    func hear(_ n: News) {
        switch n.event {
        case "outside":
            mac = Place(n)
            if !macDone || !working {
                if n.own, !n.url.isEmpty { open(n.url) } else { page = nil }
            }
            guard working, !macDone else { return }
            switch n.state {
            case "on": askDevice()
            case "login": enter(.login)
            case "approval": enter(.approval)
            case "tailscale_off": fail(.tailscaleOff)
            case "logged_out": fail(.macLogin)
            case "failed", "no_tailscale": fail(.mac)
            default: break
            }
        case "device_outside": answered(n)
        case "tried_outside":
            guard step == .trying else { return }
            if n.state.isEmpty, n.code.isEmpty {
                on = true
                preferences.set(true, forKey: "outside")
                stop(.idle)
                turned?()
                return
            }
            // The two hear of each other within seconds, not at once.
            misses += 1
            if misses > 8 { fail(n.code == "other_account" ? .accounts(mac: mac.account, device: device.account) : .silent) }
        case "used": used = n.bytes
        default: break
        }
    }

    private func answered(_ n: News) {
        let mine = working && macDone && step != .trying
        guard n.code.isEmpty else {
            guard mine else { return }
            if n.code == "update_device" { return fail(.updateDevice) }
            misses += 1
            if misses > 5 { fail(.away) }
            return
        }
        device = Place(n)
        guard mine else { return }
        misses = 0
        page = nil
        switch n.state {
        case "login" where !n.url.isEmpty:
            enter(.login)
            open(n.url)
        case "approval": enter(.approval)
        case "on":
            if !n.url.isEmpty {
                enter(.login)
                return open(n.url)
            }
            // The page to log in at takes a moment to come.
            if renews, !opened, device.expires == before { return }
            guard sameAccount else { return fail(.accounts(mac: mac.account, device: device.account)) }
            guard !n.addr.isEmpty else { return }
            enter(.trying)
            moved?(n.addr)
            send?(Order("try_outside"))
        case "off", "failed": fail(.device)
        default: break
        }
    }

    /// What the device said when this Mac connected to it.
    func connected(_ told: String, near: Bool) {
        switch told {
        case "off": if on, !working { device = Place(); device.state = "off"; moved?(nil) }
        case "login": if !working { device.state = "login" }
        case "": break
        default:
            if device.state != "on" { device.state = "on" }
            if on || working { moved?(told) }
        }
        // For the end of its login.
        if on, !working, told != "off", Date().timeIntervalSince(asked) > 12 * 3600 { ask() }
    }

    /// Another device is meant now.
    func changed() {
        if working { cancel() }
        device = Place()
        used = 0
        asked = .distantPast
        if case .failed = step { step = .idle }
    }
}
