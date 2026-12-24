import XCTest
@testable import CoredoitMac

/// Everything happens in a home folder of its own. The stand-in commands behave like the real ones where it matters;
/// with COREDOIT_REAL_AI=1 the real ones run there too.
final class ProgramTests: XCTestCase {
    private var home: URL!
    private let tool = "/Applications/Coredoit Android Use.app/Contents/Helpers/coredoit-mcp"

    override func setUpWithError() throws {
        home = FileManager.default.temporaryDirectory.appendingPathComponent("cdp " + UUID().uuidString).resolvingSymlinksInPath()
        try FileManager.default.createDirectory(at: home.appendingPathComponent("bin"), withIntermediateDirectories: true)
    }
    override func tearDown() { try? FileManager.default.removeItem(at: home) }

    private var shell: Shell { Shell(environment: ["HOME": home.path, "PATH": home.path + "/bin:/usr/bin:/bin"]) }

    private func write(_ name: String, _ text: String) throws {
        let at = home.appendingPathComponent("bin/" + name)
        try text.write(to: at, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: at.path)
    }

    private func standIns() throws {
        try write("claude", #"""
        #!/usr/bin/python3
        import json, os, sys
        p = os.path.join(os.environ["HOME"], ".claude.json"); a = sys.argv[1:]
        d = json.load(open(p)) if os.path.exists(p) else {}
        s = d.setdefault("mcpServers", {}); mode = os.environ["HOME"] + "/fail"; fail = open(mode).read() if os.path.exists(mode) else ""
        assert a[0] == "mcp" and a[2:4] == ["--scope", "user"], a
        if a[1] == "add":
            if fail == "add": print("boom"); sys.exit(1)
            if a[4] in s: print("already exists"); sys.exit(1)
            assert a[5] == "--"; s[a[4]] = {"type": "stdio", "command": a[6] + ("x" if fail == "wrong" else ""), "args": a[7:], "env": {}}
        elif a[1] == "add-json": s[a[4]] = json.loads(a[5])
        elif a[1] == "remove":
            if fail == "remove" or a[4] not in s: sys.exit(1)
            del s[a[4]]
        json.dump(d, open(p, "w"))
        """#)
        try write("codex", #"""
        #!/usr/bin/python3
        import json, os, re, sys
        p = os.path.join(os.environ["HOME"], ".codex", "config.toml"); a = sys.argv[1:]; os.makedirs(os.path.dirname(p), exist_ok=True)
        t = open(p).read() if os.path.exists(p) else ""; m = re.search(r"(?ms)^\[mcp_servers\.coredoit\]\n(.*?)(?=^\[|\Z)", t)
        mode = os.environ["HOME"] + "/fail"; fail = open(mode).read() if os.path.exists(mode) else ""
        flaky = os.environ["HOME"] + "/flaky"
        if a[1] == "get":
            print("WARNING: something")
            left = int(open(flaky).read()) if os.path.exists(flaky) else 0
            if left: open(flaky, "w").write(str(left - 1)); print("Error: busy"); sys.exit(1)
            if not m: print("Error: No MCP server named 'coredoit' found."); sys.exit(1)
            f = dict(l.split(" = ", 1) for l in m.group(1).strip().splitlines())
            print(json.dumps({"transport": {"type": "stdio", "command": json.loads(f["command"]), "args": json.loads(f.get("args", "[]"))}, "limit": f.get("tool_timeout_sec")}, indent=1)); sys.exit()
        if fail == "race" and a[1] == "add": open(p, "a").write("\n[theirs]\nx = 1\n"); sys.exit(1)
        if fail == "flaky" and a[1] == "remove": open(flaky, "w").write("5")
        if fail == a[1]: sys.exit(1)
        if m: t = t[:m.start()] + t[m.end():]
        if a[1] == "add": t += "[mcp_servers.coredoit]\ncommand = %s\n" % json.dumps(a[4]) + ("args = %s\n" % json.dumps(a[5:]) if a[5:] else "")
        open(p, "w").write(t)
        """#)
    }

    private func real(_ name: String) throws {
        guard ProcessInfo.processInfo.environment["COREDOIT_REAL_AI"] == "1" else { throw XCTSkip("only with COREDOIT_REAL_AI=1") }
        guard let there = Shell.login().find(name) else { throw XCTSkip("\(name) is not here") }
        try FileManager.default.createSymbolicLink(at: home.appendingPathComponent("bin/" + name), withDestinationURL: there.resolvingSymlinksInPath())
        let node = Shell.login().find("node")
        if let node { try? FileManager.default.createSymbolicLink(at: home.appendingPathComponent("bin/node"), withDestinationURL: node.resolvingSymlinksInPath()) }
    }

    private func roundTrip(_ p: any Program, failures: Bool) throws {
        let r = Registrar(shell: shell, tool: tool), at = try XCTUnwrap(shell.find(p.tool))
        XCTAssertEqual(r.look(p), .none)
        try r.add(p, replacing: nil)
        XCTAssertEqual(r.look(p), .current)
        try r.add(p, replacing: nil) // nothing to do
        // The app is somewhere else now.
        let moved = Registrar(shell: shell, tool: "/Users/x/Applications/Coredoit Android Use.app/Contents/Helpers/coredoit-mcp")
        guard case .moved(let entry) = moved.look(p) else { return XCTFail("\(moved.look(p))") }
        try moved.add(p, replacing: entry)
        XCTAssertEqual(moved.look(p), .current)
        try moved.remove(p)
        XCTAssertEqual(r.look(p), .none)
        try r.remove(p) // nothing there
        // The program from before.
        XCTAssertEqual(p.add(shell, at, Entry(command: "/usr/bin/python3", arguments: ["-B", "/a b/codex_private.py", "--notice", "/a b/PairNotice"])).status, 0)
        guard case .bridge(let old) = r.look(p) else { return XCTFail("\(r.look(p))") }
        XCTAssertThrowsError(try r.add(p, replacing: nil), "replaced without the owner knowing")
        XCTAssertEqual(r.look(p), .bridge(old))
        if failures {
            let before = try Data(contentsOf: p.place(shell))
            // Codex replaces an entry by adding one, so it does not need the removal to work.
            for step in ["add"] + (p.id == "claude" ? ["remove", "wrong"] : []) {
                try step.write(to: home.appendingPathComponent("fail"), atomically: true, encoding: .utf8)
                XCTAssertThrowsError(try r.add(p, replacing: old), step) { XCTAssertTrue(($0 as? Trouble)?.text.contains("그대로") == true || ($0 as? Trouble)?.text.contains("되돌렸습니다") == true, "\($0)") }
                XCTAssertEqual(r.look(p), .bridge(old), step)
            }
            try FileManager.default.removeItem(at: home.appendingPathComponent("fail"))
            if p.id == "codex" { XCTAssertEqual(try Data(contentsOf: p.place(shell)), before) }
        }
        try r.add(p, replacing: old)
        XCTAssertEqual(r.look(p), .current)
        try r.remove(p)
        // Somebody else's entry of the same name: shown, replaced only on purpose, never removed.
        XCTAssertEqual(p.add(shell, at, Entry(command: "/usr/bin/true", arguments: ["hello"])).status, 0)
        guard case .other(let theirs) = r.look(p) else { return XCTFail("\(r.look(p))") }
        XCTAssertThrowsError(try r.remove(p))
        XCTAssertEqual(r.look(p), .other(theirs))
    }

    func testClaude() throws { try standIns(); try roundTrip(ClaudeCode(), failures: true) }
    func testCodex() throws { try standIns(); try roundTrip(Codex(), failures: true) }
    func testTheRealClaude() throws { try real("claude"); try roundTrip(ClaudeCode(), failures: false) }
    func testTheRealCodex() throws { try real("codex"); try roundTrip(Codex(), failures: false) }

    func testOtherSettingsStay() throws {
        try standIns()
        let claude = home.appendingPathComponent(".claude.json"), codex = home.appendingPathComponent(".codex/config.toml")
        try #"{"theme":"dark","mcpServers":{"mine":{"command":"x"}},"projects":{"/p":{"mcpServers":{"coredoit":{"command":"local"}}}}}"#.write(to: claude, atomically: true, encoding: .utf8)
        try FileManager.default.createDirectory(at: codex.deletingLastPathComponent(), withIntermediateDirectories: true)
        try "model = \"m\"\n[mcp_servers.mine]\ncommand = \"x\"\n".write(to: codex, atomically: true, encoding: .utf8)
        let r = Registrar(shell: shell, tool: tool)
        for p in [ClaudeCode(), Codex()] as [any Program] {
            XCTAssertEqual(r.look(p), .none, "only the list for every folder counts")
            try r.add(p, replacing: nil)
            try r.remove(p)
        }
        let left = try JSONSerialization.jsonObject(with: Data(contentsOf: claude)) as! [String: Any]
        XCTAssertEqual(left["theme"] as? String, "dark")
        XCTAssertEqual((left["mcpServers"] as? [String: Any])?.keys.sorted(), ["mine"])
        XCTAssertEqual(try String(contentsOf: codex, encoding: .utf8), "model = \"m\"\n[mcp_servers.mine]\ncommand = \"x\"\n")
    }

    /// A time limit the owner had added comes back with the entry.
    func testAFailedChangeKeepsWhatTheCommandCannotWrite() throws {
        try standIns()
        let codex = home.appendingPathComponent(".codex/config.toml")
        try FileManager.default.createDirectory(at: codex.deletingLastPathComponent(), withIntermediateDirectories: true)
        let text = "[mcp_servers.coredoit]\ncommand = \"/usr/bin/python3\"\nargs = [\"/a/codex_private.py\"]\ntool_timeout_sec = 55\n"
        try text.write(to: codex, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: codex.path)
        try "add".write(to: home.appendingPathComponent("fail"), atomically: true, encoding: .utf8)
        let r = Registrar(shell: shell, tool: tool)
        guard case .bridge(let old) = r.look(Codex()) else { return XCTFail() }
        XCTAssertThrowsError(try r.add(Codex(), replacing: old))
        XCTAssertEqual(try String(contentsOf: codex, encoding: .utf8), text)
        XCTAssertEqual(try FileManager.default.attributesOfItem(atPath: codex.path)[.posixPermissions] as? Int, 0o600)
    }

    /// The program writes its own list while this app tries, or does not answer for a moment. Neither loses anything.
    func testAFailedChangeAtABadMoment() throws {
        try standIns()
        let codex = home.appendingPathComponent(".codex/config.toml")
        try FileManager.default.createDirectory(at: codex.deletingLastPathComponent(), withIntermediateDirectories: true)
        let ours = "[mcp_servers.coredoit]\ncommand = \"/usr/bin/python3\"\nargs = [\"/a/codex_private.py\"]\ntool_timeout_sec = 55\n"
        let r = Registrar(shell: shell, tool: tool)
        for mode in ["race", "flaky"] {
            try ("model = \"m\"\n\n" + ours + "\n[mcp_servers.mine]\ncommand = \"x\"\n").write(to: codex, atomically: true, encoding: .utf8)
            guard case .bridge(let old) = r.look(Codex()) else { return XCTFail() }
            try mode.write(to: home.appendingPathComponent("fail"), atomically: true, encoding: .utf8)
            XCTAssertThrowsError(try r.add(Codex(), replacing: old), mode) { XCTAssertTrue(($0 as? Trouble)?.text.contains("되돌렸습니다") == true, "\($0)") }
            XCTAssertEqual(r.look(Codex()), .bridge(old), mode)
            let text = try String(contentsOf: codex, encoding: .utf8)
            for part in ["model = \"m\"", "tool_timeout_sec = 55", "[mcp_servers.mine]"] + (mode == "race" ? ["[theirs]\nx = 1"] : []) {
                XCTAssertEqual(text.components(separatedBy: part).count, 2, "\(mode): \(part)\n\(text)")
            }
        }
    }

    func testTheTablesOfTheEntry() {
        let text = "a = 1\n[mcp_servers.coredoit]\ncommand = \"x\"\n[mcp_servers.\"coredoit\".env]\nK = \"v\"\n\n[mcp_servers.coredoit2]\ny = 2\n"
        let parts = Codex.split(Data(text.utf8))
        XCTAssertEqual(parts.ours, ["[mcp_servers.coredoit]", "command = \"x\"", "[mcp_servers.\"coredoit\".env]", "K = \"v\""])
        XCTAssertEqual(parts.rest, ["a = 1", "[mcp_servers.coredoit2]", "y = 2"])
    }

    /// A token would have to pass through the arguments of a command, where other users of this Mac can see it.
    func testAnEntryWithATokenStays() throws {
        try standIns()
        let list = home.appendingPathComponent(".claude.json")
        let text = #"{"mcpServers":{"coredoit":{"type":"stdio","command":"python3","args":["/a/codex_private.py"],"env":{"TOKEN":"t"}}}}"#
        try text.write(to: list, atomically: true, encoding: .utf8)
        let r = Registrar(shell: shell, tool: tool)
        guard case .bridge(let old) = r.look(ClaudeCode()) else { return XCTFail() }
        XCTAssertThrowsError(try r.add(ClaudeCode(), replacing: old)) { XCTAssertTrue(($0 as? Trouble)?.text.contains("그대로") == true) }
        XCTAssertEqual(try String(contentsOf: list, encoding: .utf8), text)
    }

    func testAListThatCannotBeRead() throws {
        try standIns()
        try "{ not json".write(to: home.appendingPathComponent(".claude.json"), atomically: true, encoding: .utf8)
        let r = Registrar(shell: shell, tool: tool)
        XCTAssertEqual(r.look(ClaudeCode()), .unreadable)
        XCTAssertThrowsError(try r.add(ClaudeCode(), replacing: nil))
        XCTAssertEqual(try String(contentsOf: home.appendingPathComponent(".claude.json"), encoding: .utf8), "{ not json")
    }

    func testTheCommandByHandHasTheSameWords() {
        let r = Registrar(shell: shell, tool: "/a/It's here.app/x")
        XCTAssertEqual(r.command(ClaudeCode()), #"claude mcp add --scope user coredoit -- '/a/It'\''s here.app/x'"#)
        XCTAssertEqual(r.command(Codex()), #"codex mcp add coredoit -- '/a/It'\''s here.app/x'"#)
    }

    func testAProgramThatIsNotHereOrHangs() throws {
        XCTAssertEqual(Registrar(shell: shell, tool: tool).look(Codex()), .absent)
        try write("sleepy", "#!/bin/sh\nsleep 30 &\nsleep 30\n")
        let began = Date()
        XCTAssertEqual(shell.run(try XCTUnwrap(shell.find("sleepy")), [], limit: 0.5).status, -1)
        try write("quick", "#!/bin/sh\nsleep 30 &\necho done\n")
        XCTAssertEqual(shell.run(try XCTUnwrap(shell.find("quick")), [], limit: 5).text, "done\n", "waits for what it left running")
        XCTAssertLessThan(Date().timeIntervalSince(began), 5)
    }

    func testTheLoginShellKnowsThePath() throws {
        let s = Shell.login(from: ["HOME": home.path, "PATH": "/usr/bin:/bin", "USER": NSUserName()])
        XCTAssertEqual(s.environment["HOME"], home.path)
        for part in ["/usr/bin", home.path + "/.local/bin", "/opt/homebrew/bin"] { XCTAssertTrue(s.environment["PATH"]!.split(separator: ":").contains(Substring(part)), part) }
    }

    func testTheAppMovesToItsPlace() throws {
        let app = home.appendingPathComponent("Downloads/Coredoit Android Use.app"), places = [home.appendingPathComponent("closed"), home.appendingPathComponent("Applications")]
        func make(_ at: URL, _ id: String, _ text: String, _ number: String = "4") throws {
            try FileManager.default.createDirectory(at: at.appendingPathComponent("Contents/Helpers"), withIntermediateDirectories: true)
            try PropertyListSerialization.data(fromPropertyList: ["CFBundleIdentifier": id, "CFBundleVersion": number], format: .xml, options: 0).write(to: at.appendingPathComponent("Contents/Info.plist"))
            try text.write(to: at.appendingPathComponent("Contents/Helpers/coredoit-mcp"), atomically: true, encoding: .utf8)
        }
        try make(app, "one", "1")
        try FileManager.default.createDirectory(at: places[0], withIntermediateDirectories: true, attributes: [.posixPermissions: 0o555])
        var here = Location(bundle: app, folders: places)
        XCTAssertThrowsError(try here.settle(), "not signed at all")
        XCTAssertFalse(FileManager.default.fileExists(atPath: places[1].appendingPathComponent("Coredoit Android Use.app").path))
        here.intact = { _ in true }
        XCTAssertFalse(here.settled)
        let there = Location(bundle: try here.settle(), folders: places)
        XCTAssertTrue(there.settled)
        XCTAssertEqual(try String(contentsOfFile: there.tool, encoding: .utf8), "1")
        try make(app, "one", "2")
        _ = try here.settle()
        XCTAssertEqual(try String(contentsOfFile: there.tool, encoding: .utf8), "2")
        try make(app, "one", "old", "3")
        XCTAssertThrowsError(try here.settle(), "a newer one is there")
        try make(app, "one", "damaged", "10")
        here.intact = { _ in false }
        XCTAssertThrowsError(try here.settle())
        here.intact = { _ in true }
        try make(app, "two", "3")
        XCTAssertThrowsError(try here.settle())
        XCTAssertEqual(try String(contentsOfFile: there.tool, encoding: .utf8), "2")
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: places[1].path), ["Coredoit Android Use.app"], "nothing is left lying around")
    }

    @MainActor func testTheOwnerAddsAndRemoves() async throws {
        try standIns()
        let s = Stand(self)
        s.model = Model(engine: s.engine, finder: s.finder, vault: s.vault, preferences: s.preferences,
                        location: Location(bundle: URL(fileURLWithPath: "/Applications/Coredoit Android Use.app"), folders: [URL(fileURLWithPath: "/Applications")]),
                        socket: "", version: "1", computer: "", environment: shell.environment)
        s.model.start()
        await until("the search") { s.model.searched }
        XCTAssertEqual(s.model.programs.map(\.registration), [.none, .none])
        XCTAssertEqual(s.model.place("claude"), "~/.claude.json")
        s.model.register("claude")
        // The app waits with ending until the list is whole again.
        var ended = false
        XCTAssertTrue(s.model.changing)
        s.model.whenIdle = { ended = true }
        await until("the end") { ended }
        XCTAssertFalse(s.model.changing)
        await until("the entry") { s.model.programs[0].registration == .current && !s.model.programs[0].busy }
        XCTAssertTrue(s.model.heard.isEmpty)
        s.engine.tell("clients") { $0.clients = [.init(id: "1", name: "claude-code")] }
        XCTAssertEqual(s.model.heard, ["claude"])
        XCTAssertEqual(s.model.speakerName("1"), "Claude Code")
        s.model.unregister("claude")
        await until("its removal") { s.model.programs[0].registration == .none && !s.model.programs[0].busy }
        try "add".write(to: home.appendingPathComponent("fail"), atomically: true, encoding: .utf8)
        s.model.register("codex")
        await until("the trouble") { s.model.programs[1].trouble != nil }
        XCTAssertEqual(s.model.programs[1].registration, .none)
    }
}
