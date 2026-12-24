import Foundation

/// Runs the commands of AI programs as the owner's terminal would. An app started from the Dock gets a shorter PATH, and
/// many of these programs need the longer one even to start.
public struct Shell: Sendable {
    public struct Done: Equatable { public var status: Int32; public var text: String }
    public var environment: [String: String]
    public var home: URL { URL(fileURLWithPath: environment["HOME"] ?? NSHomeDirectory(), isDirectory: true) }
    public init(environment: [String: String]) { self.environment = environment }

    /// Asks the login shell for its environment. When it does not answer, the usual places still are looked through.
    public static func login(from base: [String: String] = ProcessInfo.processInfo.environment) -> Shell {
        var shell = Shell(environment: base)
        let mark = "--coredoit--"
        let program = getpwuid(getuid()).map { String(cString: $0.pointee.pw_shell) } ?? "/bin/zsh"
        let told = shell.run(URL(fileURLWithPath: program), ["-l", "-i", "-c", "printf '%s' '\(mark)'; /usr/bin/env -0; printf '%s' '\(mark)'"], limit: 8).text
        let parts = told.components(separatedBy: mark)
        if parts.count >= 3 {
            for line in parts[parts.count - 2].split(separator: "\0") {
                if let equals = line.firstIndex(of: "=") {
                    shell.environment[String(line[..<equals])] = String(line[line.index(after: equals)...])
                }
            }
        }
        let home = base["HOME"] ?? NSHomeDirectory()
        shell.environment["HOME"] = home
        let known = [home + "/.local/bin", home + "/.claude/local", "/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin", "/usr/sbin", "/sbin"]
        var path = (shell.environment["PATH"] ?? "").split(separator: ":").map(String.init)
        path += known.filter { !path.contains($0) }
        shell.environment["PATH"] = path.joined(separator: ":")
        return shell
    }

    public func find(_ name: String) -> URL? {
        (environment["PATH"] ?? "").split(separator: ":").lazy
            .filter { $0.hasPrefix("/") }
            .map { URL(fileURLWithPath: String($0)).appendingPathComponent(name) }
            .first { FileManager.default.isExecutableFile(atPath: $0.path) && !$0.hasDirectoryPath }
    }

    /// Output goes through a file, so that something the command leaves running cannot keep this waiting. The file has no
    /// name any more by the time something is in it: an environment can hold secrets.
    public func run(_ program: URL, _ arguments: [String], limit: TimeInterval = 60) -> Done {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent("coredoit-" + UUID().uuidString)
        guard FileManager.default.createFile(atPath: file.path, contents: nil, attributes: [.posixPermissions: 0o600]),
              let out = try? FileHandle(forUpdating: file) else { return Done(status: -1, text: "") }
        try? FileManager.default.removeItem(at: file)
        defer { try? out.close() }
        let p = Process()
        p.executableURL = program
        p.arguments = arguments
        p.environment = environment
        p.currentDirectoryURL = home // never inside a project with settings of its own
        p.standardInput = FileHandle.nullDevice
        p.standardOutput = out
        p.standardError = out
        let over = DispatchSemaphore(value: 0)
        p.terminationHandler = { _ in over.signal() }
        do { try p.run() } catch { return Done(status: 127, text: "") }
        if over.wait(timeout: .now() + limit) == .timedOut {
            p.terminate()
            if over.wait(timeout: .now() + 2) == .timedOut { kill(p.processIdentifier, SIGKILL) }
            return Done(status: -1, text: "")
        }
        try? out.seek(toOffset: 0)
        let text = (try? out.readToEnd()).map { String(decoding: $0, as: UTF8.self) } ?? ""
        return Done(status: p.terminationStatus, text: text)
    }
}
