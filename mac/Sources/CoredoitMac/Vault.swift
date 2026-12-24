import CryptoKit
import Foundation

public struct Device: Codable, Equatable, Identifiable {
    public var key: String
    public var name: String
    /// Where it was reached last. Only a hint: the key proves who answers there.
    public var addr: String
    public var added: Date
    /// Where it is in the owner's Tailscale network, for when it is somewhere else.
    public var outside: String?
    /// For one session only, never written down.
    public var once = false
    public var id: String { key }
    enum CodingKeys: String, CodingKey { case key, name, addr, added, outside }
}

/// What stays on this Mac: its private key and the devices it knows, together in one place.
public struct Saved: Codable, Equatable {
    public var seed: Data
    public var devices: [Device] = []
    public var chosen: String?
    public static func fresh() -> Saved {
        Saved(seed: SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) })
    }
}

public protocol Vault {
    /// nil when nothing was saved yet. Any other trouble is an error: a new key would make every device forget this Mac.
    func load() throws -> Saved?
    func save(_ saved: Saved) throws
}

/// A file only this user can read, sealed for a key that cannot leave this Mac's Secure Enclave. A copy of the file is
/// worth nothing on another computer. A program of the same user could still have the enclave open it here.
///
/// The login keychain would be the usual place, but without a paid Apple account it ties an item to one exact build: every
/// new version would ask for the login password before it could start.
public struct SealedFile: Vault {
    let file: URL
    public init(file: URL) { self.file = file }

    private struct Box: Codable {
        var key: Data? // the enclave's own wrapping of the key; nil on a Mac without one
        var sender: Data?
        var sealed: Data
    }
    private typealias Key = SecureEnclave.P256.KeyAgreement.PrivateKey
    private static let suite = HPKE.Ciphersuite.P256_SHA256_AES_GCM_256
    private static let purpose = Data("coredoit this-mac 1".utf8)

    public func load() throws -> Saved? { try open()?.saved }

    private func open() throws -> (saved: Saved, key: Key?)? {
        let raw: Data
        do { raw = try Data(contentsOf: file) } catch CocoaError.fileReadNoSuchFile { return nil }
        let box = try JSONDecoder().decode(Box.self, from: raw)
        guard let wrapped = box.key, let sender = box.sender else {
            return (try JSONDecoder().decode(Saved.self, from: box.sealed), nil)
        }
        let key = try Key(dataRepresentation: wrapped)
        var reader = try HPKE.Recipient(privateKey: key, ciphersuite: Self.suite, info: Self.purpose, encapsulatedKey: sender)
        return (try JSONDecoder().decode(Saved.self, from: reader.open(box.sealed)), key)
    }

    public func save(_ saved: Saved) throws {
        let plain = try JSONEncoder().encode(saved)
        var box = Box(sealed: plain)
        if SecureEnclave.isAvailable {
            // Only a key that has just opened the file is used again: the file may come from another Mac.
            let key = try (try? open())?.key ?? Self.fresh()
            var writer = try HPKE.Sender(recipientKey: key.publicKey, ciphersuite: Self.suite, info: Self.purpose)
            box = Box(key: key.dataRepresentation, sender: writer.encapsulatedKey, sealed: try writer.seal(plain))
        }
        let files = FileManager.default, folder = file.deletingLastPathComponent()
        try files.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        let next = folder.appendingPathComponent("." + file.lastPathComponent + "-" + UUID().uuidString)
        defer { try? files.removeItem(at: next) }
        guard files.createFile(atPath: next.path, contents: try JSONEncoder().encode(box), attributes: [.posixPermissions: 0o600]) else {
            throw CocoaError(.fileWriteUnknown)
        }
        // On the disk before it takes the place of the old one: a power cut must not leave an empty file.
        let written = try FileHandle(forWritingTo: next)
        if fcntl(written.fileDescriptor, F_FULLFSYNC) != 0 { try written.synchronize() }
        try written.close()
        guard rename(next.path, file.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
    }

    /// Usable while the screen is locked too, because an AI may start this app then.
    private static func fresh() throws -> Key {
        guard let access = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly, .privateKeyUsage, nil) else {
            throw CocoaError(.fileWriteUnknown)
        }
        return try Key(accessControl: access)
    }
}
