import AppKit
import Observation
import SwiftUI

/// The window, the sign in the menu bar and what macOS tells the app. The app goes on in the menu bar when its window is
/// closed: AI programs reach the device only through it.
@MainActor public final class AppDelegate: NSObject, NSApplicationDelegate, NSWindowDelegate, NSMenuDelegate {
    private let background: Bool
    private let model: Model
    private var window: NSWindow?
    private var bar: NSStatusItem?
    private var clock: Timer?
    private var called = Date.distantPast

    public init(background: Bool) {
        self.background = background
        let bundle = Bundle.main
        let location = Location(bundle: bundle.bundleURL)
        let folder = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/Coredoit")
        model = Model(engine: EngineProcess(program: location.engine), finder: Bonjour(), vault: SealedFile(file: folder.appendingPathComponent("this-mac")), preferences: .standard,
                      location: location, socket: folder.appendingPathComponent("run/mcp.sock").path,
                      version: bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0",
                      computer: Host.current().localizedName ?? "Mac",
                      tailnet: folder.appendingPathComponent("tailnet").path)
        super.init()
    }

    public func applicationDidFinishLaunching(_ note: Notification) {
        NSApp.mainMenu = menus()
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        let menu = NSMenu()
        menu.delegate = self
        item.menu = menu
        bar = item
        sign()
        model.wanted = { [weak self] in
            // An AI may ask again and again; the window comes forward once a minute at most.
            guard let self, self.window?.isKeyWindow != true, Date().timeIntervalSince(self.called) > 60 else { return }
            self.called = Date()
            self.show()
        }
        model.outside.browse = { NSWorkspace.shared.open($0) }
        model.start()
        // An AI program that starts the app must not take the keyboard from the owner. A first start has something to ask.
        if !background { show() } else { NSApp.setActivationPolicy(.accessory) }
        clock = .scheduledTimer(withTimeInterval: 15, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { self?.model.tick(visible: self?.window?.isVisible == true) }
        }
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.model.check() }
        }
    }

    /// Draws the sign again whenever what it shows has changed.
    private func sign() {
        withObservationTracking {
            let title = "\(appName): \(model.device == nil ? "기기 없음" : model.advice.title)"
            bar?.button?.image = NSImage(systemSymbolName: model.symbol, accessibilityDescription: title)
            bar?.button?.toolTip = title
        } onChange: { [weak self] in
            DispatchQueue.main.async { self?.sign() }
        }
    }

    public func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows: Bool) -> Bool {
        show()
        return false
    }

    public func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard model.changing else { return .terminateNow }
        model.whenIdle = { sender.reply(toApplicationShouldTerminate: true) }
        return .terminateLater
    }

    public func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { false }

    @objc private func show() {
        if window == nil {
            let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 520, height: 640), styleMask: [.titled, .closable, .miniaturizable, .resizable], backing: .buffered, defer: false)
            w.title = appName
            w.contentView = NSHostingView(rootView: RootView(model: model) { [weak self] in self?.move() })
            w.isReleasedWhenClosed = false
            w.delegate = self
            w.center()
            w.setFrameAutosaveName("main")
            window = w
        }
        NSApp.setActivationPolicy(.regular)
        window?.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        model.check()
    }

    public func windowWillClose(_ note: Notification) { NSApp.setActivationPolicy(.accessory) }

    private func move() {
        do {
            let target = try model.location.settle()
            // This copy has to be gone before the other one listens.
            let again = Process()
            again.executableURL = URL(fileURLWithPath: "/bin/sh")
            again.arguments = ["-c", "while kill -0 \"$1\" 2>/dev/null; do sleep 0.1; done; exec /usr/bin/open \"$2\"", "sh", String(getpid()), target.path]
            try again.run()
            NSApp.terminate(nil)
        } catch {
            let alert = NSAlert()
            alert.messageText = "옮기지 못했습니다"
            alert.informativeText = (error as? Trouble)?.text ?? "Finder에서 응용 프로그램 폴더로 직접 옮긴 뒤 여세요."
            alert.runModal()
        }
    }

    // MARK: Menus

    public func menuNeedsUpdate(_ menu: NSMenu) {
        menu.removeAllItems()
        func line(_ text: String) { let i = NSMenuItem(title: text, action: nil, keyEquivalent: ""); i.isEnabled = false; menu.addItem(i) }
        func act(_ text: String, _ action: Selector, _ value: String? = nil) {
            let i = NSMenuItem(title: text, action: action, keyEquivalent: "")
            i.target = self
            i.representedObject = value
            menu.addItem(i)
        }
        if let fault = model.fault { line(fault.words.title) } else if let device = model.device {
            line("\(device.name) · \(model.advice.title)")
            if !model.holder.isEmpty { line("쓰는 AI: \(model.speakerName(model.holder))") }
            if !model.holder.isEmpty, !model.off {
                for c in model.clients where c.id != model.holder { act("\(model.speakerName(c.id))에 넘기기", #selector(handOver), c.id) }
            }
            act(model.off ? "다시 연결" : "연결 끊기", #selector(turn))
        } else { line("연결한 기기가 없습니다") }
        menu.addItem(.separator())
        act("\(appName) 열기", #selector(show))
        act("종료(AI가 부르면 다시 켜짐)", #selector(quit))
    }

    @objc private func turn() { model.setOff(!model.off) }
    @objc private func handOver(_ item: NSMenuItem) { if let id = item.representedObject as? String { model.handOver(id) } }
    @objc private func quit() { NSApp.terminate(nil) }

    /// Copying and pasting in a text field needs these entries.
    private func menus() -> NSMenu {
        let bar = NSMenu()
        func add(_ title: String, _ items: [NSMenuItem]) {
            let top = NSMenuItem(), menu = NSMenu(title: title)
            items.forEach(menu.addItem)
            top.submenu = menu
            bar.addItem(top)
        }
        add(appName, [
            NSMenuItem(title: "\(appName)에 관하여", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: ""), .separator(),
            NSMenuItem(title: "\(appName) 가리기", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h"),
            NSMenuItem(title: "\(appName) 종료", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")])
        add("편집", [
            NSMenuItem(title: "오려두기", action: #selector(NSText.cut(_:)), keyEquivalent: "x"),
            NSMenuItem(title: "복사하기", action: #selector(NSText.copy(_:)), keyEquivalent: "c"),
            NSMenuItem(title: "붙여넣기", action: #selector(NSText.paste(_:)), keyEquivalent: "v"),
            NSMenuItem(title: "전체 선택", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")])
        add("윈도우", [
            NSMenuItem(title: "닫기", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w"),
            NSMenuItem(title: "최소화", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")])
        return bar
    }
}
