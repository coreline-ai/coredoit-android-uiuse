import Foundation
import Observation

/// Everything the windows and the menu show, and what happens when the owner does something there. It decides which
/// device is meant and how often a number may be tried; the device alone decides what an AI may do.
@MainActor @Observable public final class Model {
    // MARK: The device

    public enum Link: Equatable { case looking, connected, noSession, held, notSaved, wrongDevice, updateDevice, updateComputer, away }
    public private(set) var devices: [Device] = []
    public private(set) var chosen: String?
    public private(set) var link = Link.looking
    public private(set) var off = false
    public private(set) var clients: [News.AI] = []
    public private(set) var holder = ""
    /// macOS keeps this app out of the local network.
    public private(set) var refused = false
    public private(set) var found: [Found] = []
    /// The way it was reached last, "wifi" or "outside".
    public private(set) var way = ""
    /// Why it was not, where the engine knows.
    public private(set) var why = ""
    public let outside: Outside
    public var device: Device? { devices.first { $0.key == chosen } }
    /// A device announces a session here, whichever it is.
    public var announced: Bool { found.contains { $0.mode == .session } }

    // MARK: A number

    public enum PinTrouble: Equatable { case wrong(left: Int), closed, full, device, unsure, away, broken, updateDevice, updateComputer, notKept }
    public enum Pairing: Equatable { case open, checking, failed(PinTrouble), stopped }
    public struct Candidate: Equatable, Identifiable {
        public enum State: Equatable { case checking, ready, away, updateDevice, updateComputer }
        public var addr: String
        public var state: State
        public var typed = false
        public var id: String { addr }
    }
    public private(set) var pairing = Pairing.open
    public private(set) var pin = ""
    public private(set) var candidates: [Candidate] = []
    public private(set) var picked: String?
    /// Nothing was found for a while; time to explain.
    public private(set) var slow = false
    private var misses = 0
    private var looks: [String: Int] = [:]
    /// The one device a number would go to, or nil while that is not clear.
    public var target: String? {
        let ready = candidates.filter { $0.state == .ready }.map(\.addr)
        // Chosen by the owner, and no other one takes its place.
        if let picked { return ready.contains(picked) ? picked : nil }
        return ready.count == 1 ? ready[0] : nil
    }
    /// What the owner can choose from, when there is a choice to make.
    public var choice: [Candidate] {
        let ready = candidates.filter { $0.state == .ready }
        return ready.count > 1 || target == nil ? ready : []
    }

    // MARK: The way through

    public enum Page: Equatable { case number, programs, trial, home }
    public private(set) var page = Page.number
    public enum Fault: Equatable { case locked, otherCopy, engine, folder }
    public private(set) var fault: Fault?
    /// The device let this Mac in for one session, and that is over.
    public private(set) var parted: String?
    public private(set) var heard: Set<String> = [] // programs that have really used the tool

    // MARK: AI programs

    public struct Listed: Identifiable {
        public let program: any Program
        public var registration: Registration
        public var busy = false
        public var trouble: String?
        public var isNew = false
        public var id: String { program.id }
    }
    public private(set) var programs: [Listed] = []
    public private(set) var searched = false
    private var registrar: Registrar?

    public let location: Location
    public var settled: Bool { location.settled }

    /// Called when an AI needs the owner at this window.
    public var wanted: (() -> Void)?

    private let engine: any Engine
    private let finder: any Finder
    private let vault: any Vault
    private let preferences: UserDefaults
    private let socket: String
    private let version: String
    private let computer: String
    private let available: [any Program]
    private let environment: [String: String]
    private var saved: Saved?
    private var ready = false
    private var restarts = 0
    private var told: Order?

    public init(engine: any Engine, finder: any Finder, vault: any Vault, preferences: UserDefaults, location: Location,
                socket: String, version: String, computer: String, programs: [any Program] = [ClaudeCode(), Codex()],
                environment: [String: String] = ProcessInfo.processInfo.environment, tailnet: String = "") {
        self.engine = engine
        self.finder = finder
        self.vault = vault
        self.preferences = preferences
        self.location = location
        self.socket = socket
        self.version = version
        self.computer = computer
        self.available = programs
        self.environment = environment
        outside = Outside(preferences: preferences, folder: tailnet)
        off = preferences.bool(forKey: "off")
        heard = Set(preferences.stringArray(forKey: "heard") ?? [])
        engine.heard = { [weak self] in self?.hear($0) }
        engine.ended = { [weak self] in self?.engineEnded() }
        finder.changed = { [weak self] in self?.found($0) }
        finder.refused = { [weak self] in self?.refused = $0 }
        outside.send = { [weak self] in if self?.ready == true { self?.engine.send($0) } }
        outside.moved = { [weak self] in self?.moved($0) }
        outside.turned = { [weak self] in self?.route() }
    }

    // MARK: Beginning

    public func start() {
        open()
        finder.start()
        searchPrograms()
    }

    /// Also what "try again" does after a fault.
    public func open() {
        fault = nil
        restarts = 0
        do {
            if saved == nil {
                if let old = try vault.load() { saved = old } else {
                    let new = Saved.fresh()
                    try vault.save(new)
                    saved = new
                }
            }
        } catch {
            fault = .locked
            return
        }
        devices = saved!.devices
        chosen = saved!.chosen ?? devices.first?.key
        if devices.isEmpty { page = .number } else if page == .number { page = preferences.bool(forKey: "finished") ? .home : .programs }
        beginEngine()
        waitForDevices()
    }

    /// The owner gives up what cannot be read, for example after moving to another Mac. Every device needs a number again.
    public func startOver() {
        guard fault == .locked else { return }
        let new = Saved.fresh()
        guard (try? vault.save(new)) != nil else { return }
        saved = new
        open()
    }

    private func beginEngine() {
        guard let saved else { return }
        ready = false
        told = nil
        clients = []
        holder = ""
        engine.start()
        var order = Order("start")
        order.seed = saved.seed.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        order.socket = socket
        order.app = version
        engine.send(order)
    }

    private func engineEnded() {
        ready = false
        clients = []
        holder = ""
        if pairing == .checking { pairing = .failed(.broken) }
        guard fault == nil else { return }
        restarts += 1
        if restarts > 5 { fault = .engine; return }
        let pause = Double(restarts)
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(pause))
            guard let self, !self.ready, self.fault == nil else { return }
            self.beginEngine()
        }
    }

    // MARK: News

    private func hear(_ n: News) {
        switch n.event {
        case "ready":
            ready = true
            var turn = Order("turn")
            turn.off = off
            engine.send(turn)
            outside.ready()
            route()
            candidates.forEach { look($0.addr) }
        case "device":
            restarts = 0
            reached(n)
        case "clients":
            clients = n.clients
            holder = n.holder
            for p in available where n.clients.contains(where: { $0.name == p.speaker }) && !heard.contains(p.id) {
                heard.insert(p.id)
                preferences.set(Array(heard).sorted(), forKey: "heard")
            }
        case "looked": looked(n)
        case "paired": paired(n)
        case "wanted": wanted?()
        case "outside", "device_outside", "tried_outside", "used": outside.hear(n)
        case "error":
            switch n.code {
            case "running": fault = .otherCopy
            case "socket": fault = .folder
            case "start", "seed": fault = .engine
            default: break
            }
        default: break
        }
    }

    private func reached(_ n: News) {
        switch n.state {
        case "connected": link = .connected
        case "no_session": link = .noSession
        case "held": link = .held
        case "not_saved": link = .notSaved
        case "wrong_device": link = .wrongDevice
        case "update_device": link = .updateDevice
        case "update_computer": link = .updateComputer
        default: link = .away
        }
        why = n.code
        way = n.route.hasPrefix("wifi") ? "wifi" : n.route
        if link == .connected || link == .noSession { outside.connected(n.outside, near: near) }
        let addr = n.route.hasPrefix("wifi ") ? String(n.route.dropFirst(5)) : ""
        if !addr.isEmpty, let i = devices.firstIndex(where: { $0.key == chosen }), devices[i].addr != addr {
            devices[i].addr = addr
            keep()
        }
        if link == .away, announced { hurry() }
        // A device that let this Mac in once has forgotten it now.
        if link == .notSaved, let device, device.once {
            parted = device.name
            forget(device.key)
        }
    }

    // MARK: Where the device is

    /// It is announced, so it should answer. The first attempt of a new version of this app may hang, or the owner is
    /// still answering macOS's question about the local network.
    private func hurry() {
        guard hurrying == nil else { return }
        hurrying = Task { [weak self] in
            for _ in 0..<5 {
                guard let pause = self?.pause else { return }
                try? await Task.sleep(for: pause)
                guard let self, self.link == .away, self.announced else { break }
                self.check()
            }
            self?.hurrying = nil
        }
    }
    private var hurrying: Task<Void, Never>?
    var pause = Duration.seconds(2)

    /// In the same Wi-Fi, and it answers.
    public var near: Bool { way == "wifi" && (link == .connected || link == .noSession) }

    /// It can be asked to let this Mac in from outside.
    public var askable: Bool { near || device?.outside != nil }

    private func moved(_ addr: String?) {
        guard let i = devices.firstIndex(where: { $0.key == chosen }), devices[i].outside != addr else { return }
        devices[i].outside = addr
        keep()
        route()
    }

    private func found(_ list: [Found]) {
        found = list
        let there = Set(list.filter { $0.mode == .pair }.map(\.addr))
        candidates.removeAll { !$0.typed && !there.contains($0.addr) }
        for addr in there.sorted() where !candidates.contains(where: { $0.addr == addr }) { consider(addr) }
        looks = looks.filter { key, _ in candidates.contains { $0.addr == key } }
        if let gone = picked, !candidates.contains(where: { $0.addr == gone }) {
            picked = nil
            pin = "" // it was meant for that one
        }
        route()
    }

    /// Tells the engine where the chosen device may be, and has it look. The key decides whether it is the right one.
    private func route() {
        guard ready else { return }
        var order = Order("device")
        if let device {
            // Where it was last counts among many announcements: anybody in the network can make some.
            var places = found.filter { $0.mode == .session }.map(\.addr)
            if places.count > 8 { places = places.filter { $0 == device.addr } + places.filter { $0 != device.addr }.prefix(7) }
            if !device.addr.isEmpty, !places.contains(device.addr) { places.append(device.addr) }
            order.key = device.key
            order.routes = places.map { .init(name: "wifi \($0)", addr: $0) }
            if outside.on || outside.working, let addr = device.outside { order.routes?.append(.init(name: "outside", addr: addr)) }
        }
        if order != told {
            told = order
            engine.send(order)
        }
        check()
    }

    public func check() {
        if ready, device != nil { engine.send(Order("check")) }
    }

    /// Looks again from time to time. An announcement may stay behind after its device has gone, and a session may end
    /// without a word.
    public func tick(visible: Bool) {
        ticks += 1
        // Nothing announces a device that is somewhere else, so it is looked for now and then.
        if visible || announced || link == .connected || link == .held || outside.on && device?.outside != nil && ticks % 4 == 0 { check() }
    }
    private var ticks = 0

    public func choose(_ key: String) {
        guard key != chosen, devices.contains(where: { $0.key == key }) else { return }
        chosen = key
        link = .looking
        outside.changed()
        keep()
        route()
    }

    public func forget(_ key: String) {
        devices.removeAll { $0.key == key }
        if chosen == key {
            chosen = devices.first?.key
            link = .looking
            outside.changed()
        }
        keep()
        route()
        if devices.isEmpty, page == .home || page == .number { addDevice() }
    }

    @discardableResult private func keep() -> Bool {
        guard var next = saved else { return false }
        next.devices = devices.filter { !$0.once }
        next.chosen = next.devices.contains { $0.key == chosen } ? chosen : next.devices.first?.key
        if next == saved { return true }
        do { try vault.save(next) } catch { return false }
        saved = next
        return true
    }

    public func setOff(_ value: Bool) {
        off = value
        preferences.set(value, forKey: "off")
        var order = Order("turn")
        order.off = value
        engine.send(order)
        if !value { route() }
    }

    public func handOver(_ id: String) {
        var order = Order("hand_over")
        order.to = id
        engine.send(order)
    }

    // MARK: The number

    public func addDevice() {
        page = .number
        pairing = .open
        pin = ""
        picked = nil
        candidates.removeAll { $0.typed }
        candidates.forEach { look($0.addr) }
        waitForDevices()
    }

    private var waiting: Task<Void, Never>?
    private func waitForDevices() {
        waiting?.cancel()
        slow = false
        waiting = Task { [weak self] in
            try? await Task.sleep(for: .seconds(10))
            guard !Task.isCancelled, let self, self.candidates.allSatisfy({ $0.state != .ready }) else { return }
            self.slow = true
        }
    }

    private func consider(_ addr: String, typed: Bool = false) {
        candidates.append(.init(addr: addr, state: .checking, typed: typed))
        look(addr)
    }

    /// An announcement is only a hint. The engine connects once, without using a number, and only while the owner wants
    /// to add a device.
    private func look(_ addr: String) {
        guard let i = candidates.firstIndex(where: { $0.addr == addr }) else { return }
        candidates[i].state = .checking
        guard ready, page == .number else { return }
        var order = Order("look")
        order.addr = addr
        engine.send(order)
    }

    private func looked(_ n: News) {
        guard let i = candidates.firstIndex(where: { $0.addr == n.addr }) else { return }
        switch n.code {
        case "": candidates[i].state = .ready
        case "update_device": candidates[i].state = .updateDevice
        case "update_computer": candidates[i].state = .updateComputer
        default:
            candidates[i].state = .away
            slow = true
            // The owner may still be answering macOS's question about the local network.
            let tries = looks[n.addr, default: 0]
            looks[n.addr] = tries + 1
            if tries < 20, !candidates[i].typed {
                let addr = n.addr
                Task { [weak self] in
                    try? await Task.sleep(for: .seconds(3))
                    guard let self, self.candidates.contains(where: { $0.addr == addr && $0.state == .away }) else { return }
                    self.look(addr)
                }
            }
        }
        submit()
    }

    /// The address the owner reads on the device, for a network where devices do not see each other's announcements.
    public func typeAddress(_ text: String) -> Bool {
        guard let addr = Self.address(text) else { return false }
        candidates.removeAll { $0.typed && $0.addr != addr }
        picked = addr
        if candidates.contains(where: { $0.addr == addr }) { look(addr) } else { consider(addr, typed: true) }
        return true
    }

    nonisolated static func address(_ text: String) -> String? {
        let parts = text.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: ":", omittingEmptySubsequences: false)
        guard parts.count == 1 || parts.count == 2 else { return nil }
        let numbers = parts[0].split(separator: ".", omittingEmptySubsequences: false).map { UInt8($0) }
        guard numbers.count == 4, !numbers.contains(nil) else { return nil }
        let port = parts.count == 2 ? UInt16(parts[1]) : 28471
        guard let port, port > 0 else { return nil }
        return numbers.map { String($0!) }.joined(separator: ".") + ":\(port)"
    }

    public func pick(_ addr: String) {
        picked = addr
        submit()
    }

    /// Takes what the owner types or pastes: "482 913" is the same as "482913".
    public func type(_ text: String) {
        guard pairing != .checking, pairing != .stopped else { return }
        let digits = text.compactMap(\.wholeNumberValue).filter { (0...9).contains($0) }.map(String.init).joined()
        let next = String(digits.prefix(6))
        guard next != pin else { return }
        pin = next
        if !pin.isEmpty { pairing = .open }
        submit()
    }

    /// Sends a whole number, once, to one device. It is gone after that, right or wrong.
    private func submit() {
        guard pairing == .open, pin.count == 6, let target, ready else { return }
        var order = Order("pair")
        order.addr = target
        order.pin = pin
        order.name = computer
        pin = ""
        pairing = .checking
        engine.send(order)
    }

    /// The owner goes on after three wrong numbers. Whoever sits in between gets a guess with each attempt, so there is
    /// no going on by itself.
    public func resume() {
        misses = 0
        pairing = .open
    }

    private func paired(_ n: News) {
        guard pairing == .checking else { return }
        func fail(_ trouble: PinTrouble) { pairing = .failed(trouble) }
        switch n.code {
        case "":
            misses = 0
            outside.changed()
            let device = Device(key: n.key, name: n.name.isEmpty ? "이름 없는 기기" : n.name, addr: n.addr, added: Date(), once: n.once)
            devices.removeAll { $0.key == n.key }
            devices.append(device)
            chosen = n.key
            link = .looking
            guard keep() else {
                devices.removeAll { $0.key == n.key }
                chosen = devices.first?.key
                return fail(.notKept)
            }
            pairing = .open
            parted = nil
            page = preferences.bool(forKey: "finished") ? .home : .programs
            route()
        case "pin":
            misses += 1
            if misses >= 3 { pairing = .stopped } else { fail(.wrong(left: n.left)) }
        case "closed": fail(.closed)
        case "full": fail(.full)
        case "device": fail(.device)
        case "unsure": fail(.unsure)
        case "update_device": fail(.updateDevice)
        case "update_computer": fail(.updateComputer)
        case "away":
            fail(.away)
            look(n.addr)
        default: fail(.broken)
        }
    }

    // MARK: The way through

    public func next() {
        switch page {
        case .number: if !devices.isEmpty { page = .home }
        case .programs: page = .trial
        case .trial:
            preferences.set(true, forKey: "finished")
            page = .home
        case .home: break
        }
    }

    public func back() {
        switch page {
        case .number: if !devices.isEmpty { pin = ""; page = preferences.bool(forKey: "finished") ? .home : .programs }
        case .trial: page = .programs
        default: break
        }
    }

    // MARK: AI programs

    /// The list of an AI program is being changed. Ending now could leave it without its entry.
    public var changing: Bool { programs.contains { $0.busy } }
    /// Called once, when nothing is being changed any more.
    public var whenIdle: (() -> Void)?
    private func idle() {
        guard !changing, let whenIdle else { return }
        self.whenIdle = nil
        whenIdle()
    }

    public func searchPrograms() {
        let tool = location.tool, available = available, environment = environment
        Task { [weak self] in
            let (registrar, list) = await Task.detached {
                let r = Registrar(shell: .login(from: environment), tool: tool)
                return (r, available.map { ($0, r.look($0)) })
            }.value
            guard let self else { return }
            self.registrar = registrar
            self.programs = list.map { p, now in
                let old = self.programs.first { $0.id == p.id }
                return Listed(program: p, registration: now, trouble: old?.trouble, isNew: old?.isNew ?? false)
            }
            self.searched = true
        }
    }

    /// For pictures of the pages.
    func show(_ list: [Listed]) { programs = list; searched = true }

    /// The same as add, for a program this app does not find.
    public func command(_ id: String) -> String {
        guard let p = available.first(where: { $0.id == id }) else { return "" }
        return Registrar(shell: Shell(environment: [:]), tool: location.tool).command(p)
    }

    /// Where the list of a program is.
    public func place(_ id: String) -> String {
        guard let p = available.first(where: { $0.id == id }), let registrar else { return "" }
        let path = p.place(registrar.shell).path, home = registrar.shell.home.path
        return path.hasPrefix(home + "/") ? "~" + path.dropFirst(home.count) : path
    }

    /// The owner has seen what is there now and agreed to this.
    public func register(_ id: String) {
        guard settled, let item = programs.first(where: { $0.id == id }) else { return }
        let old: Entry? = switch item.registration {
        case .moved(let e), .bridge(let e), .other(let e): e
        default: nil
        }
        change(id, isNew: true) { try $0.add($1, replacing: old) }
    }

    public func unregister(_ id: String) {
        heard.remove(id)
        preferences.set(Array(heard).sorted(), forKey: "heard")
        change(id, isNew: false) { try $0.remove($1) }
    }

    private func change(_ id: String, isNew: Bool, _ act: @escaping @Sendable (Registrar, any Program) throws -> Void) {
        guard let i = programs.firstIndex(where: { $0.id == id }), !programs[i].busy, let registrar else { return }
        let p = programs[i].program
        programs[i].busy = true
        programs[i].trouble = nil
        Task { [weak self] in
            let (trouble, now) = await Task.detached { () -> (String?, Registration) in
                var trouble: String?
                do { try act(registrar, p) } catch { trouble = (error as? Trouble)?.text ?? "\(p.name)의 설정을 바꾸지 못했습니다." }
                return (trouble, registrar.look(p))
            }.value
            guard let self, let i = self.programs.firstIndex(where: { $0.id == id }) else { return }
            self.programs[i].busy = false
            defer { self.idle() }
            self.programs[i].trouble = trouble
            self.programs[i].registration = now
            self.programs[i].isNew = isNew && trouble == nil
        }
    }
}
