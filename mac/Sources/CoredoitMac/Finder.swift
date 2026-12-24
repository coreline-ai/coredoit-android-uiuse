import Foundation
import dnssd

/// A device that announces itself in this network. The name changes every time and says nothing about whose it is.
public struct Found: Equatable, Identifiable {
    public enum Mode: String { case pair, session }
    public var name: String
    public var addr: String
    public var mode: Mode
    public var id: String { name }
    public init(name: String, addr: String, mode: Mode) { self.name = name; self.addr = addr; self.mode = mode }
}

@MainActor public protocol Finder: AnyObject {
    var changed: (([Found]) -> Void)? { get set }
    /// Whether macOS keeps this app from looking around in the local network.
    var refused: ((Bool) -> Void)? { get set }
    func start()
}

/// Bonjour through its C interface, which is the only one that gives an address without connecting to it.
@MainActor public final class Bonjour: Finder {
    public var changed: (([Found]) -> Void)?
    public var refused: ((Bool) -> Void)?
    private let type: String
    private var browse: Query?
    private var steps: [String: Query] = [:]
    private var found: [String: Found] = [:]
    private var again: DispatchWorkItem?
    private var missed = false // there was no room for another announcement

    /// Anybody in the network can announce anything, and as much as they like.
    private static let room = 50

    public init(type: String = "_coredoit-use._tcp") { self.type = type }

    public func start() {
        again?.cancel()
        browse = nil
        steps = [:]
        found = [:]
        missed = false
        changed?([])
        let q = Query()
        browse = q
        q.reply = { [weak self] in self?.browsed($0) }
        q.began(DNSServiceBrowse(&q.ref, 0, 0, type, "local.", { _, flags, at, error, name, _, _, me in
            Query.of(me).tell(.init(error: error, flags: flags, at: at, text: name.map { String(cString: $0) } ?? ""))
        }, q.me))
    }

    private func browsed(_ r: Query.Reply) {
        guard r.error == kDNSServiceErr_NoError else {
            refused?(r.error == kDNSServiceErr_PolicyDenied)
            // The answer to macOS's question, or the service itself, may come back at any time.
            let work = DispatchWorkItem { [weak self] in self?.start() }
            again = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 5, execute: work)
            return
        }
        refused?(false)
        // A Mac with a cable and Wi-Fi hears the same device on both, and may lose only one of them.
        let id = "\(r.at) \(r.text)"
        if r.flags & UInt32(kDNSServiceFlagsAdd) == 0 {
            steps[id] = nil
            if found.removeValue(forKey: id) != nil { tell() }
            if missed, steps.count < Self.room / 2 { start() }
        } else if steps[id] == nil {
            if steps.count < Self.room { resolve(id, r.text, r.at) } else { missed = true }
        }
    }

    private func resolve(_ id: String, _ name: String, _ at: UInt32) {
        let q = Query()
        steps[id] = q
        q.reply = { [weak self] r in
            guard let self, r.error == kDNSServiceErr_NoError, let mode = Found.Mode(rawValue: r.mode) else { return }
            self.locate(id, name, r.at, host: r.text, port: r.port, mode)
        }
        q.began(DNSServiceResolve(&q.ref, 0, at, name, type, "local.", { _, _, at, error, _, host, port, size, txt, me in
            var length: UInt8 = 0
            var mode = ""
            if error == kDNSServiceErr_NoError, let value = TXTRecordGetValuePtr(size, txt, "mode", &length) {
                mode = String(decoding: UnsafeRawBufferPointer(start: value, count: Int(length)), as: UTF8.self)
            }
            Query.of(me).tell(.init(error: error, at: at, text: host.map { String(cString: $0) } ?? "", port: UInt16(bigEndian: port), mode: mode))
        }, q.me))
    }

    private func locate(_ id: String, _ name: String, _ at: UInt32, host: String, port: UInt16, _ mode: Found.Mode) {
        let q = Query()
        q.reply = { [weak self] r in
            guard let self, r.error == kDNSServiceErr_NoError, r.flags & UInt32(kDNSServiceFlagsAdd) != 0, !r.text.isEmpty else { return }
            let now = Found(name: name, addr: "\(r.text):\(port)", mode: mode)
            if self.found[id] != now { self.found[id] = now; self.tell() }
        }
        // The device listens on its Wi-Fi address of version 4 only.
        q.began(DNSServiceGetAddrInfo(&q.ref, 0, at, DNSServiceProtocol(kDNSServiceProtocol_IPv4), host, { _, flags, at, error, _, address, _, me in
            var text = ""
            if error == kDNSServiceErr_NoError, let address, address.pointee.sa_family == sa_family_t(AF_INET) {
                var buffer = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                address.withMemoryRebound(to: sockaddr_in.self, capacity: 1) {
                    var raw = $0.pointee.sin_addr
                    inet_ntop(AF_INET, &raw, &buffer, socklen_t(buffer.count))
                }
                text = String(cString: buffer)
            }
            Query.of(me).tell(.init(error: error, flags: flags, at: at, text: text))
        }, q.me))
        steps[id] = q
    }

    private func tell() {
        var seen = Set<String>()
        changed?(found.values.sorted { ($0.addr, $0.name) < ($1.addr, $1.name) }.filter { seen.insert("\($0.mode) \($0.addr)").inserted })
    }
}

/// One question to the Bonjour service. It ends when nobody holds it any more. Everything happens on the main queue.
final class Query {
    struct Reply { var error: DNSServiceErrorType; var flags: DNSServiceFlags = 0; var at: UInt32 = 0; var text = ""; var port: UInt16 = 0; var mode = "" }
    var ref: DNSServiceRef?
    var reply: (@MainActor (Reply) -> Void)?
    var me: UnsafeMutableRawPointer { Unmanaged.passUnretained(self).toOpaque() }
    static func of(_ context: UnsafeMutableRawPointer?) -> Query { Unmanaged<Query>.fromOpaque(context!).takeUnretainedValue() }

    func began(_ error: DNSServiceErrorType) {
        var error = error
        if error == kDNSServiceErr_NoError { error = DNSServiceSetDispatchQueue(ref, .main) } else { ref = nil }
        if error != kDNSServiceErr_NoError {
            DispatchQueue.main.async { [weak self] in self?.tell(Reply(error: error)) }
        }
    }

    func tell(_ r: Reply) {
        // The reply may let go of this question.
        let reply = reply
        MainActor.assumeIsolated { reply?(r) }
    }

    deinit { if let ref { DNSServiceRefDeallocate(ref) } }
}
