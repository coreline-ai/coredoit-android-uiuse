import Foundation
import Security

/// Where this app runs from. AI programs start its tool by path, and macOS ties its permissions to an app that stays.
public struct Location {
    public var bundle: URL
    public var folders: [URL]
    /// Whether an app is complete and as it was signed.
    var intact: (URL) -> Bool = { app in
        var code: SecStaticCode?
        guard SecStaticCodeCreateWithPath(app as CFURL, [], &code) == errSecSuccess, let code else { return false }
        return SecStaticCodeCheckValidity(code, SecCSFlags(rawValue: kSecCSStrictValidate | kSecCSCheckNestedCode | kSecCSCheckAllArchitectures), nil) == errSecSuccess
    }
    public init(bundle: URL, folders: [URL] = [URL(fileURLWithPath: "/Applications", isDirectory: true),
                                               FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Applications", isDirectory: true)]) {
        self.bundle = bundle
        self.folders = folders
    }
    public var tool: String { bundle.appendingPathComponent("Contents/Helpers/coredoit-mcp").path }
    public var engine: URL { bundle.appendingPathComponent("Contents/Helpers/coredoit-engine") }

    public var settled: Bool {
        let folder = bundle.deletingLastPathComponent().resolvingSymlinksInPath().path
        return folders.contains { $0.resolvingSymlinksInPath().path == folder }
    }

    /// Copies the app to the first folder that takes it. An older copy of the same app there is replaced as a whole;
    /// anything else of that name is left alone.
    public func settle() throws -> URL {
        let files = FileManager.default
        for (i, folder) in folders.enumerated() {
            if i > 0 { try? files.createDirectory(at: folder, withIntermediateDirectories: true) }
            guard files.isWritableFile(atPath: folder.path) else { continue }
            let target = folder.appendingPathComponent(bundle.lastPathComponent)
            let fresh = folder.appendingPathComponent(".coredoit-" + UUID().uuidString + ".app")
            defer { try? files.removeItem(at: fresh) }
            func copy() throws {
                try files.copyItem(at: bundle, to: fresh)
                guard intact(fresh) else { throw Trouble("앱 파일이 온전하지 않아 옮기지 않았습니다. 앱을 다시 받으세요.") }
            }
            if files.fileExists(atPath: target.path) {
                guard let mine = info(bundle, "CFBundleIdentifier"), info(target, "CFBundleIdentifier") == mine else {
                    throw Trouble("\(folder.path)에 같은 이름의 다른 앱이 있어 옮기지 않았습니다.")
                }
                guard (info(target, "CFBundleVersion") ?? "").compare(info(bundle, "CFBundleVersion") ?? "", options: .numeric) != .orderedDescending else {
                    throw Trouble("\(folder.path)에 더 새 판이 이미 있습니다. 그 앱을 여세요.")
                }
                try copy()
                _ = try files.replaceItemAt(target, withItemAt: fresh)
            } else {
                try copy()
                try files.moveItem(at: fresh, to: target)
            }
            return target
        }
        throw Trouble("응용 프로그램 폴더에 쓸 수 없습니다. Finder에서 직접 옮겨 주세요.")
    }

    private func info(_ app: URL, _ key: String) -> String? {
        let raw = try? Data(contentsOf: app.appendingPathComponent("Contents/Info.plist"))
        return raw.flatMap { try? PropertyListSerialization.propertyList(from: $0, format: nil) as? [String: Any] }?[key] as? String
    }
}
