import Foundation

/// One line to the connection engine, a program of its own in this app.
public struct Order: Encodable, Equatable {
    public struct Route: Encodable, Equatable { public var name: String; public var addr: String }
    public var op: String
    public var seed: String?
    public var socket: String?
    public var app: String?
    public var key: String?
    public var routes: [Route]?
    public var to: String?
    public var off: Bool?
    public var addr: String?
    public var pin: String?
    public var name: String?
    public var on: Bool?
    public var folder: String?
    public var renew: Bool?
    public init(_ op: String) { self.op = op }
}

/// One line from it.
public struct News: Decodable, Equatable, Sendable {
    public struct AI: Decodable, Equatable, Identifiable, Sendable { public var id: String; public var name: String }
    public var event = ""
    public var state = ""
    public var route = ""
    public var holder = ""
    public var clients: [AI] = []
    public var code = ""
    public var addr = ""
    public var key = ""
    public var name = ""
    public var app = ""
    public var once = false
    public var left = 0
    public var outside = ""
    public var bytes: Int64 = 0
    public var url = ""
    public var account = ""
    public var expires: Int64 = 0
    public var own = false
    public init(_ event: String) { self.event = event }

    enum Name: String, CodingKey { case event, state, route, holder, clients, code, addr, key, name, app, once, left, outside, bytes, url, account, expires, own }
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: Name.self)
        func text(_ n: Name) throws -> String { try c.decodeIfPresent(String.self, forKey: n) ?? "" }
        event = try text(.event); state = try text(.state); route = try text(.route); holder = try text(.holder)
        code = try text(.code); addr = try text(.addr); key = try text(.key); name = try text(.name); app = try text(.app)
        clients = try c.decodeIfPresent([AI].self, forKey: .clients) ?? []
        once = try c.decodeIfPresent(Bool.self, forKey: .once) ?? false
        left = try c.decodeIfPresent(Int.self, forKey: .left) ?? 0
        outside = try text(.outside); url = try text(.url); account = try text(.account)
        bytes = try c.decodeIfPresent(Int64.self, forKey: .bytes) ?? 0
        expires = try c.decodeIfPresent(Int64.self, forKey: .expires) ?? 0
        own = try c.decodeIfPresent(Bool.self, forKey: .own) ?? false
    }
}

@MainActor public protocol Engine: AnyObject {
    var heard: ((News) -> Void)? { get set }
    var ended: (() -> Void)? { get set }
    func start()
    func send(_ order: Order)
    func stop()
}

/// The engine ends when this app does, because its standard input closes then.
@MainActor public final class EngineProcess: Engine {
    public var heard: ((News) -> Void)?
    public var ended: (() -> Void)?
    private let program: URL
    private var process: Process?
    private var input: FileHandle?

    public init(program: URL) {
        self.program = program
        signal(SIGPIPE, SIG_IGN) // an engine that has just died is noticed by its end, not by a crash here
    }

    public func start() {
        stop()
        let p = Process(), orders = Pipe(), news = Pipe()
        p.executableURL = program
        p.standardInput = orders
        p.standardOutput = news
        p.standardError = FileHandle.nullDevice
        let lines = Lines()
        news.fileHandleForReading.readabilityHandler = { [weak self, weak p] handle in
            let data = handle.availableData
            if data.isEmpty { handle.readabilityHandler = nil; return }
            let told = lines.add(data).compactMap { try? JSONDecoder().decode(News.self, from: $0) }
            DispatchQueue.main.async {
                guard let self, let p, self.process === p else { return }
                told.forEach { self.heard?($0) }
            }
        }
        p.terminationHandler = { [weak self] p in
            DispatchQueue.main.async {
                guard let self, self.process === p else { return }
                self.process = nil
                self.input = nil
                self.ended?()
            }
        }
        process = p
        input = orders.fileHandleForWriting
        do { try p.run() } catch {
            process = nil
            input = nil
            DispatchQueue.main.async { self.ended?() }
        }
    }

    public func send(_ order: Order) {
        guard let input, var line = try? JSONEncoder().encode(order) else { return }
        line.append(0x0A)
        try? input.write(contentsOf: line)
    }

    public func stop() {
        let old = process
        process = nil
        try? input?.close()
        input = nil
        old?.terminate()
    }
}

/// Puts the pieces of a stream together to whole lines. Used by one reader at a time.
final class Lines: @unchecked Sendable {
    private var rest = Data()
    func add(_ data: Data) -> [Data] {
        rest.append(data)
        var whole: [Data] = []
        while let end = rest.firstIndex(of: 0x0A) {
            whole.append(rest[rest.startIndex..<end])
            rest = Data(rest[rest.index(after: end)...])
        }
        return whole
    }
}
