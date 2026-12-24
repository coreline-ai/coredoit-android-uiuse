import Foundation

/// An entry named "coredoit" in the list of an AI program.
public struct Entry: Equatable, Sendable {
    public var command: String
    public var arguments: [String]
    /// The whole entry as the program keeps it, to put it back.
    public var whole: String
    /// It holds more than a command, such as a token, and could only come back through the arguments of another command.
    public var guarded: Bool
    public init(command: String, arguments: [String] = [], whole: String = "", guarded: Bool = false) {
        self.command = command; self.arguments = arguments; self.whole = whole; self.guarded = guarded
    }
    public var line: String { ([command] + arguments).map { $0.contains(" ") ? "\"\($0)\"" : $0 }.joined(separator: " ") }
}

public enum Registration: Equatable, Sendable {
    case absent // the program is not on this Mac
    case none
    case current
    case moved(Entry) // this app, at a place where it is no longer
    case bridge(Entry) // the Python program from before this app
    case other(Entry) // somebody else's, or changed by hand
    case unreadable
}

public struct Trouble: Error, Equatable {
    public var text: String
    public init(_ text: String) { self.text = text }
}

/// An AI program that starts tools of its own and keeps a list of them. Only its own commands change that list.
public protocol Program: Sendable {
    var id: String { get }
    var name: String { get }
    var tool: String { get }
    /// What it calls itself when it connects.
    var speaker: String { get }
    /// Where its list is, for the owner to read.
    func place(_ shell: Shell) -> URL
    func entry(_ shell: Shell, _ at: URL) throws -> Entry?
    func add(_ shell: Shell, _ at: URL, _ entry: Entry) -> Shell.Done
    func remove(_ shell: Shell, _ at: URL) -> Shell.Done
    /// Puts back what was there. before is the list as it was then.
    func restore(_ shell: Shell, _ at: URL, _ entry: Entry, before: Data?) -> Bool
}

extension Program {
    /// Looks more than once: the program may be writing its list just now.
    func sure(_ shell: Shell, _ at: URL) throws -> Entry? {
        for _ in 0..<2 {
            if let there = try? entry(shell, at) as Entry?? { return there }
            Thread.sleep(forTimeInterval: 0.3)
        }
        return try entry(shell, at)
    }
}

public let entryName = "coredoit"

public struct ClaudeCode: Program {
    public let id = "claude", name = "Claude Code", tool = "claude", speaker = "claude-code"
    public init() {}

    public func place(_ shell: Shell) -> URL {
        let folder = shell.environment["CLAUDE_CONFIG_DIR"].map { URL(fileURLWithPath: $0, isDirectory: true) } ?? shell.home
        return folder.appendingPathComponent(".claude.json")
    }

    public func entry(_ shell: Shell, _ at: URL) throws -> Entry? {
        let file = place(shell)
        guard FileManager.default.fileExists(atPath: file.path) else { return nil }
        guard let data = try? Data(contentsOf: file), let all = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw Trouble("Claude Code의 설정을 읽을 수 없습니다.")
        }
        guard let found = (all["mcpServers"] as? [String: Any])?[entryName] else { return nil }
        guard let fields = found as? [String: Any], let raw = try? JSONSerialization.data(withJSONObject: fields, options: [.sortedKeys]) else {
            throw Trouble("Claude Code의 설정을 읽을 수 없습니다.")
        }
        return Entry(command: fields["command"] as? String ?? fields["url"] as? String ?? "",
                     arguments: fields["args"] as? [String] ?? [], whole: String(decoding: raw, as: UTF8.self),
                     guarded: ["env", "headers"].contains { !((fields[$0] as? [String: Any])?.isEmpty ?? true) })
    }

    public func add(_ shell: Shell, _ at: URL, _ entry: Entry) -> Shell.Done {
        shell.run(at, ["mcp", "add", "--scope", "user", entryName, "--", entry.command] + entry.arguments)
    }

    public func remove(_ shell: Shell, _ at: URL) -> Shell.Done {
        shell.run(at, ["mcp", "remove", "--scope", "user", entryName])
    }

    /// The file changes all the time while Claude Code runs, so the entry goes back by command and never the file.
    public func restore(_ shell: Shell, _ at: URL, _ entry: Entry, before: Data?) -> Bool {
        if let there = try? sure(shell, at) {
            if there == entry { return true }
            _ = remove(shell, at)
        }
        _ = shell.run(at, ["mcp", "add-json", "--scope", "user", entryName, entry.whole])
        return (try? sure(shell, at)) == entry
    }
}

public struct Codex: Program {
    public let id = "codex", name = "Codex", tool = "codex", speaker = "codex-mcp-client"
    public init() {}

    public func place(_ shell: Shell) -> URL {
        let folder = shell.environment["CODEX_HOME"].map { URL(fileURLWithPath: $0, isDirectory: true) }
            ?? shell.home.appendingPathComponent(".codex", isDirectory: true)
        return folder.appendingPathComponent("config.toml")
    }

    private struct Shown: Decodable {
        struct Way: Decodable { var command: String?; var url: String?; var args: [String]? }
        var transport: Way
    }

    public func entry(_ shell: Shell, _ at: URL) throws -> Entry? {
        let done = shell.run(at, ["mcp", "get", entryName, "--json"])
        if done.status != 0 {
            guard done.text.contains("No MCP server named") else { throw Trouble("Codex의 설정을 읽을 수 없습니다.") }
            return nil
        }
        // Warnings may stand before the answer.
        guard let start = done.text.firstIndex(of: "{"), let shown = try? JSONDecoder().decode(Shown.self, from: Data(done.text[start...].utf8)) else {
            throw Trouble("Codex의 설정을 읽을 수 없습니다.")
        }
        return Entry(command: shown.transport.command ?? shown.transport.url ?? "", arguments: shown.transport.args ?? [], whole: String(done.text[start...]))
    }

    public func add(_ shell: Shell, _ at: URL, _ entry: Entry) -> Shell.Done {
        shell.run(at, ["mcp", "add", entryName, "--", entry.command] + entry.arguments)
    }

    public func remove(_ shell: Shell, _ at: URL) -> Shell.Done {
        shell.run(at, ["mcp", "remove", entryName])
    }

    /// Its command knows only a part of what an entry can hold, so the entry goes back as text. Whatever else has changed in
    /// the file since then stays.
    public func restore(_ shell: Shell, _ at: URL, _ entry: Entry, before: Data?) -> Bool {
        let file = place(shell).resolvingSymlinksInPath()
        guard let before, let now = try? Data(contentsOf: file) else { return false }
        if now != before {
            let old = Self.split(before), new = Self.split(now)
            let same = old.rest.filter { !$0.isEmpty } == new.rest.filter { !$0.isEmpty }
            let text = same ? before : Data((new.rest + old.ours).joined(separator: "\n").appending("\n").utf8)
            guard write(text, file) else { return false }
        }
        if (try? sure(shell, at)) == entry { return true }
        if now != before { _ = write(now, file) }
        return false
    }

    private func write(_ data: Data, _ file: URL) -> Bool {
        let rights = try? FileManager.default.attributesOfItem(atPath: file.path)[.posixPermissions]
        guard (try? data.write(to: file, options: .atomic)) != nil else { return false }
        if let rights { try? FileManager.default.setAttributes([.posixPermissions: rights], ofItemAtPath: file.path) }
        return true
    }

    /// The lines of the entry's own tables, and all the others.
    static func split(_ data: Data) -> (ours: [String], rest: [String]) {
        var ours: [String] = [], rest: [String] = [], inside = false
        for line in String(decoding: data, as: UTF8.self).components(separatedBy: "\n") {
            let bare = line.filter { !" \t\r\"'".contains($0) }
            if bare.hasPrefix("[") { inside = bare.hasPrefix("[mcp_servers.\(entryName)]") || bare.hasPrefix("[mcp_servers.\(entryName).") }
            if inside { ours.append(line) } else { rest.append(line) }
        }
        while rest.last == "" { rest.removeLast() }
        while ours.last == "" { ours.removeLast() }
        return (ours, rest)
    }
}

/// Puts this app's tool on the list of an AI program and takes it off again.
public struct Registrar: Sendable {
    public var shell: Shell
    /// The tool inside this app.
    public var tool: String
    public init(shell: Shell, tool: String) { self.shell = shell; self.tool = tool }

    public func look(_ p: Program) -> Registration {
        guard let at = shell.find(p.tool) else { return .absent }
        do {
            guard let entry = try p.sure(shell, at) else { return .none }
            return Self.whose(entry, tool: tool)
        } catch { return .unreadable }
    }

    static func whose(_ entry: Entry, tool: String) -> Registration {
        if entry.command == tool, entry.arguments.isEmpty { return .current }
        if entry.command.hasSuffix(".app/Contents/Helpers/coredoit-mcp") { return .moved(entry) }
        if entry.arguments.contains(where: { $0.hasSuffix("/codex_private.py") }) { return .bridge(entry) }
        return .other(entry)
    }

    /// Whatever was there under this name is replaced; the owner has seen it and agreed. When anything goes wrong, it
    /// comes back.
    public func add(_ p: Program, replacing agreed: Entry?) throws {
        guard let at = shell.find(p.tool) else { throw Trouble("이 Mac에서 \(p.name)을 찾지 못했습니다.") }
        let old = try p.sure(shell, at)
        if old?.command == tool, old?.arguments == [] { return }
        guard old == agreed else { throw Trouble("그 사이 \(p.name)의 등록이 바뀌어 그대로 두었습니다. 다시 확인하세요.") }
        if old?.guarded == true {
            throw Trouble("앞 등록에 토큰 같은 값이 들어 있어 그대로 두었습니다. \(p.name)에서 ‘\(entryName)’ 등록을 직접 지운 뒤 다시 추가하세요.")
        }
        let before = try? Data(contentsOf: p.place(shell))
        if old != nil { _ = p.remove(shell, at) }
        // From here on nothing ends without either the new entry or the old one.
        let done = p.add(shell, at, Entry(command: tool))
        if done.status == 0, let now = try? p.sure(shell, at), now.command == tool, now.arguments.isEmpty { return }
        guard let old else {
            if (try? p.sure(shell, at)) != nil { _ = p.remove(shell, at) }
            if case .some(.none) = try? p.sure(shell, at) as Entry?? { throw Trouble("\(p.name)에 등록하지 못했습니다. 바뀐 것은 없습니다.") }
            throw Trouble("\(p.name)에 등록하지 못했습니다. ‘\(entryName)’ 등록이 남아 있는지 \(p.name)에서 확인하세요.")
        }
        guard p.restore(shell, at, old, before: before) else {
            throw Trouble("\(p.name)에 등록하지 못했고 앞 등록도 되돌리지 못했습니다. 앞 등록: \(old.line)")
        }
        throw Trouble("\(p.name)에 등록하지 못해 앞 등록으로 되돌렸습니다.")
    }

    /// Takes away only what this app or its predecessor registered.
    public func remove(_ p: Program) throws {
        guard let at = shell.find(p.tool), let entry = try p.sure(shell, at) else { return }
        if case .other = Self.whose(entry, tool: tool) { throw Trouble("같은 이름의 다른 등록이라 그대로 두었습니다.") }
        _ = p.remove(shell, at)
        if try p.sure(shell, at) != nil { throw Trouble("\(p.name)의 등록을 지우지 못했습니다.") }
    }

    /// For a program this app does not find: the same thing by hand.
    public func command(_ p: Program) -> String {
        let quoted = "'" + tool.replacingOccurrences(of: "'", with: "'\\''") + "'"
        return p.id == "claude" ? "claude mcp add --scope user \(entryName) -- \(quoted)" : "\(p.tool) mcp add \(entryName) -- \(quoted)"
    }
}
