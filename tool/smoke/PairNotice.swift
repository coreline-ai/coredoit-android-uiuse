// Mac-only, nonactivating local comparison panel. Never display a credential.
import AppKit
guard let number = readLine(), number.range(of: "^[0-9]{6}$", options: .regularExpression) != nil,
      let frame = NSScreen.main?.visibleFrame else { exit(1) }
let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let panel = NSPanel(contentRect: NSRect(x: frame.maxX - 362, y: frame.maxY - 135,
                                       width: 350, height: 120),
                    styleMask: [.nonactivatingPanel, .titled], backing: .buffered, defer: false)
panel.title = "Coredoit · P11 사설망 연결"
panel.level = .floating
panel.ignoresMouseEvents = true
panel.hidesOnDeactivate = false
panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
let text = NSTextField(labelWithString: number)
text.font = .monospacedDigitSystemFont(ofSize: 42, weight: .semibold)
text.frame = NSRect(x: 0, y: 50, width: 350, height: 55)
text.alignment = .center
let hint = NSTextField(labelWithString: "태블릿과 번호가 같은 경우에만 승인하세요.")
hint.frame = NSRect(x: 0, y: 15, width: 350, height: 25)
hint.alignment = .center
panel.contentView?.addSubview(text)
panel.contentView?.addSubview(hint)
panel.orderFrontRegardless()
Timer.scheduledTimer(withTimeInterval: 32, repeats: false) { _ in app.terminate(nil) }
app.run()
