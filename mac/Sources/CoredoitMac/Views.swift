import AppKit
import SwiftUI

extension Color {
    /// The yellow of the device's app. Only behind dark text: on white it cannot be read.
    static let brand = Color(red: 1, green: 0.83, blue: 0)
    static let ink = Color(red: 0.06, green: 0.07, blue: 0.09)
    static let good = Color(nsColor: NSColor(name: nil) { $0.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
        ? NSColor(red: 0.36, green: 0.9, blue: 0.72, alpha: 1) : NSColor(red: 0, green: 0.45, blue: 0.3, alpha: 1) })
    static let warn = Color(nsColor: NSColor(name: nil) { $0.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua
        ? NSColor(red: 1, green: 0.62, blue: 0.5, alpha: 1) : NSColor(red: 0.7, green: 0.2, blue: 0.08, alpha: 1) })
}

struct Main: ButtonStyle {
    @Environment(\.isEnabled) private var on
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.system(size: 14, weight: .semibold))
            .padding(.horizontal, 18).padding(.vertical, 9)
            .foregroundStyle(on ? Color.ink : .secondary)
            .background(on ? AnyShapeStyle(Color.brand.opacity(configuration.isPressed ? 0.75 : 1)) : AnyShapeStyle(.quaternary), in: .rect(cornerRadius: 9))
            .contentShape(.rect)
    }
}

struct Card<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 10) { content }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(16)
            .background(Color(nsColor: .controlBackgroundColor), in: .rect(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(Color(nsColor: .separatorColor)))
    }
}

struct Note: View {
    var text: String
    var tone = Advice.Tone.calm
    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 7) {
            Image(systemName: tone == .warning ? "exclamationmark.triangle.fill" : "info.circle").accessibilityHidden(true)
            Text(text).fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
        }
        .font(.system(size: 13))
        .foregroundStyle(tone == .warning ? Color.warn : .secondary)
    }
}

public struct RootView: View {
    @Bindable var model: Model
    var move: () -> Void
    public init(model: Model, move: @escaping () -> Void) { self.model = model; self.move = move }

    public var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                if let fault = model.fault {
                    FaultView(model: model, fault: fault)
                } else {
                    if !model.settled { MoveView(move: move) }
                    if model.page != .home { Steps(page: model.page) }
                    switch model.page {
                    case .number: NumberView(model: model)
                    case .programs: ProgramsPage(model: model)
                    case .trial: TrialView(model: model)
                    case .home: HomeView(model: model)
                    }
                }
            }
            .padding(24)
            .frame(maxWidth: 620)
            .frame(maxWidth: .infinity)
        }
        .frame(minWidth: 440, idealWidth: 520, minHeight: 420, idealHeight: 620)
        .background(Color(nsColor: .windowBackgroundColor))
    }
}

struct FaultView: View {
    var model: Model
    var fault: Model.Fault
    @State private var asked = false
    var body: some View {
        Card {
            Label(fault.words.title, systemImage: "exclamationmark.triangle.fill").font(.system(size: 17, weight: .semibold))
            Text(fault.words.text).fixedSize(horizontal: false, vertical: true)
            HStack {
                Button("다시 시도") { model.open() }.buttonStyle(Main()).keyboardShortcut(.defaultAction)
                if fault == .locked { Button("새로 시작") { asked = true } }
            }
        }
        .alert("새로 시작할까요?", isPresented: $asked) {
            Button("새로 시작", role: .destructive) { model.startOver() }
            Button("취소", role: .cancel) {}
        } message: { Text("저장한 기기를 모두 잊습니다. 기기마다 번호를 다시 입력해야 하고, 기기의 ‘연결할 컴퓨터’에 남은 이 Mac은 직접 지우세요.") }
    }
}

struct MoveView: View {
    var move: () -> Void
    var body: some View {
        Card {
            Text("응용 프로그램 폴더로 옮기세요").font(.system(size: 15, weight: .semibold))
            Text("지금 위치에서는 macOS가 허용을 기억하지 못하고, AI 프로그램에 추가할 수 없습니다.").fixedSize(horizontal: false, vertical: true).foregroundStyle(.secondary)
            Button("옮기고 다시 열기", action: move)
        }
    }
}

/// Where the owner is in the first setup.
struct Steps: View {
    var page: Model.Page
    private static let names: [(Model.Page, String)] = [(.number, "번호 입력"), (.programs, "AI 추가"), (.trial, "써 보기")]
    var body: some View {
        let now = Self.names.firstIndex { $0.0 == page } ?? 0
        HStack(spacing: 8) {
            ForEach(Array(Self.names.enumerated()), id: \.offset) { i, step in
                HStack(spacing: 6) {
                    ZStack {
                        Circle().fill(i <= now ? AnyShapeStyle(Color.brand) : AnyShapeStyle(.quaternary)).frame(width: 22, height: 22)
                        if i < now { Image(systemName: "checkmark").font(.system(size: 11, weight: .bold)).foregroundStyle(Color.ink) }
                        else { Text("\(i + 1)").font(.system(size: 12, weight: .bold)).foregroundStyle(i == now ? Color.ink : .secondary) }
                    }
                    Text(step.1).font(.system(size: 13, weight: i == now ? .semibold : .regular)).foregroundStyle(i == now ? .primary : .secondary)
                        .fixedSize()
                }
                if i < Self.names.count - 1 { Rectangle().fill(.quaternary).frame(height: 1).frame(minWidth: 8) }
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("3단계 중 \(now + 1)단계, \(Self.names[now].1)")
    }
}

struct Heading: View {
    var title: String
    var text: String
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(title).font(.system(size: 22, weight: .bold)).accessibilityAddTraits(.isHeader)
            Text(text).font(.system(size: 14)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
    }
}

struct NumberView: View {
    @Bindable var model: Model
    @FocusState private var typing: Bool
    @State private var address = ""
    @State private var badAddress = false
    @State private var help = false

    var body: some View {
        if let name = model.parted { Note(text: "‘이번만 연결’한 \(name)의 세션이 끝나 연결을 지웠습니다.") }
        Heading(title: "기기의 번호를 입력하세요", text: "Android 기기의 Coredoit에서 ‘컴퓨터 연결’을 누르면 번호 6자리가 보입니다. 이 Mac과 기기는 같은 Wi-Fi에 있어야 합니다.")
        Card {
            TextField("", text: Binding(get: { shown }, set: { model.type($0) }))
                .textFieldStyle(.plain)
                .font(.system(size: 44, weight: .bold, design: .monospaced))
                .multilineTextAlignment(.center)
                .focused($typing)
                .disabled(model.pairing == .checking || model.pairing == .stopped)
                .padding(.vertical, 6)
                .background {
                    // Fainter than macOS draws a placeholder: six dark zeros look like a number already typed.
                    if model.pin.isEmpty {
                        Text("000 000").font(.system(size: 44, weight: .bold, design: .monospaced)).foregroundStyle(.quaternary).accessibilityHidden(true)
                    }
                }
                .background(Color(nsColor: .textBackgroundColor), in: .rect(cornerRadius: 10))
                .overlay(RoundedRectangle(cornerRadius: 10).strokeBorder(typing ? Color.accentColor : Color(nsColor: .separatorColor), lineWidth: typing ? 2 : 1))
                .accessibilityLabel("기기에 보이는 번호 6자리")
                .accessibilityHint("여섯 자리를 모두 입력하면 바로 확인합니다")
            HStack(spacing: 8) {
                if model.target != nil, model.pairing != .checking {
                    Image(systemName: "checkmark.circle.fill").foregroundStyle(Color.good).accessibilityHidden(true)
                } else if model.refused {
                    Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(Color.warn).accessibilityHidden(true)
                } else if !model.choice.isEmpty, model.pairing != .checking {
                    Image(systemName: "hand.point.up.left").accessibilityHidden(true)
                } else {
                    ProgressView().controlSize(.small).accessibilityHidden(true)
                }
                Text(model.search).font(.system(size: 13)).fixedSize(horizontal: false, vertical: true)
            }
            if model.refused { Button("로컬 네트워크 설정 열기") { Settings.localNetwork.open() } }
            if !model.choice.isEmpty {
                ForEach(model.choice) { c in
                    Button { model.pick(c.addr); typing = true } label: {
                        Label(Model.shown(c.addr), systemImage: model.picked == c.addr ? "largecircle.fill.circle" : "circle").font(.system(size: 14, design: .monospaced))
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(model.picked == c.addr ? .isSelected : [])
                }
            }
            if let trouble = model.pinTrouble { Note(text: trouble, tone: .warning) }
            if let warning = model.pinWarning { Note(text: warning) }
            if model.pairing == .stopped {
                Button("다시 시작") { model.resume(); typing = true }.buttonStyle(Main()).keyboardShortcut(.defaultAction)
            }
        }
        .onAppear { typing = true }
        .onChange(of: model.pairing) { _, now in
            if now != .checking, now != .stopped { typing = true }
            if let words = model.pinTrouble { AccessibilityNotification.Announcement(words).post() }
        }
        .onChange(of: model.slow) { _, now in if now { help = true } }
        DisclosureGroup("기기가 보이지 않나요?", isExpanded: $help) {
            VStack(alignment: .leading, spacing: 12) {
                Text("1. 기기에서 번호 화면이 열려 있어야 합니다. 기기 화면이 꺼지거나 다른 앱으로 나가면 닫힙니다.")
                Text("2. 두 기기의 Wi-Fi 이름이 같은지 직접 비교하세요. 주소가 비슷해도 공유기가 다르면 연결되지 않습니다.")
                Text("3. macOS가 로컬 네트워크를 물으면 ‘허용’을 누르세요. 이미 거절했다면 설정에서 켤 수 있습니다.")
                HStack {
                    Button("Wi-Fi 설정 열기") { Settings.wifi.open() }
                    Button("로컬 네트워크 설정 열기") { Settings.localNetwork.open() }
                }
                Text("4. 그래도 보이지 않으면 기기에 보이는 ‘이 기기 주소’를 입력하세요.")
                HStack {
                    TextField("192.168.0.5", text: $address).textFieldStyle(.roundedBorder).frame(maxWidth: 200).onSubmit(connect)
                        .accessibilityLabel("이 기기 주소")
                    Button("찾기", action: connect).disabled(address.isEmpty)
                }
                if badAddress { Note(text: "주소는 192.168.0.5처럼 숫자 네 묶음입니다.", tone: .warning) }
                Text("공유기가 기기끼리의 통신을 막으면 휴대폰 핫스팟에 둘 다 연결해 번호를 입력하세요.").foregroundStyle(.secondary)
            }
            .font(.system(size: 13)).fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.top, 10)
        }
        if !model.devices.isEmpty { Button("취소") { model.back() }.keyboardShortcut(.cancelAction) }
    }

    private var shown: String { model.pin.count > 3 ? model.pin.prefix(3) + " " + model.pin.dropFirst(3) : model.pin }
    private func connect() { badAddress = !model.typeAddress(address); if !badAddress { typing = true } }
}

struct ProgramsPage: View {
    @Bindable var model: Model
    var body: some View {
        Heading(title: "AI에 추가하세요", text: "이 Mac의 AI 프로그램이 기기를 쓸 수 있게 합니다. 한 번만 하면 됩니다.")
        ProgramList(model: model, inFlow: true)
        HStack {
            Spacer()
            // Going on without an AI is possible, but it is not what this page is for.
            if model.programs.contains(where: { $0.registration == .current }) {
                Button("다음") { model.next() }.buttonStyle(Main()).keyboardShortcut(.defaultAction)
            } else { Button("나중에 하기") { model.next() } }
        }
    }
}

struct ProgramList: View {
    @Bindable var model: Model
    /// In the first setup, Return adds the first program and then goes on: nothing there needs a mouse.
    var inFlow = false
    @State private var asked: String?
    @State private var removing: String?

    var body: some View {
        if !model.searched {
            HStack { ProgressView().controlSize(.small); Text("AI 프로그램을 찾고 있습니다").font(.system(size: 13)) }
        }
        ForEach(model.programs) { item in
            Card {
                HStack(alignment: .firstTextBaseline) {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(item.program.name).font(.system(size: 15, weight: .semibold))
                        HStack(spacing: 5) {
                            if item.registration == .current { Image(systemName: "checkmark.circle.fill").foregroundStyle(Color.good).accessibilityHidden(true) }
                            Text(words(item)).font(.system(size: 13)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                        }
                    }
                    Spacer()
                    if item.busy { ProgressView().controlSize(.small) }
                    switch item.registration {
                    case .absent, .unreadable: Button("다시 찾기") { model.searchPrograms() }
                    case .current: Button("지우기") { removing = item.id }.accessibilityLabel("\(item.program.name) 등록 지우기").disabled(item.busy)
                    default:
                        Button(item.registration.old == nil ? "추가" : "바꾸기") { asked = item.id }
                            .buttonStyle(Main()).disabled(item.busy || !model.settled)
                            .keyboardShortcut(item.id == first ? .defaultAction : nil)
                            .accessibilityLabel("\(item.program.name)에 \(item.registration.old == nil ? "추가" : "바꿔 넣기")")
                    }
                }
                if let trouble = item.trouble { Note(text: trouble, tone: .warning) }
                if item.registration == .current, item.isNew, !model.heard.contains(item.id) {
                    Note(text: "열려 있던 대화에는 나타나지 않습니다. \(item.program.name)에서 새 대화를 여세요.")
                }
                if item.registration == .absent {
                    Note(text: "설치돼 있는데 찾지 못했다면 터미널에서 직접 추가할 수 있습니다.")
                    Button("추가 명령 복사") { copy(model.command(item.id)) }
                }
            }
        }
        .alert(asking?.registration.old == nil ? "\(asking?.program.name ?? "")에 추가할까요?" : "앞 등록을 바꿀까요?",
               isPresented: Binding(get: { asked != nil }, set: { if !$0 { asked = nil } }), presenting: asking) { item in
            Button(item.registration.old == nil ? "추가" : "바꾸기") { model.register(item.id) }.keyboardShortcut(.defaultAction)
            Button("취소", role: .cancel) {}
        } message: { Text(change($0)) }
        .alert("등록을 지울까요?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { id in
            Button("지우기", role: .destructive) { model.unregister(id) }
            Button("취소", role: .cancel) {}
        } message: { _ in Text("AI 프로그램의 목록에서 ‘\(entryName)’만 지웁니다. 저장한 기기는 그대로 남습니다.") }
    }

    private var first: String? {
        guard inFlow, !model.programs.contains(where: { $0.registration == .current }) else { return nil }
        return model.programs.first { $0.registration != .absent && $0.registration != .unreadable }?.id
    }

    private var asking: Model.Listed? { model.programs.first { $0.id == asked } }

    private func words(_ item: Model.Listed) -> String {
        if item.registration == .current { return model.heard.contains(item.id) ? "추가됨 · 써 본 적 있음" : "추가됨" }
        return item.registration.words
    }

    /// Exactly what will be different afterwards.
    func change(_ item: Model.Listed) -> String {
        var text = "\(model.place(item.id))의 도구 목록에 ‘\(entryName)’ 하나를 넣습니다. 다른 설정은 바꾸지 않습니다.\n\n새 등록\n\(model.location.tool)"
        if let old = item.registration.old { text += "\n\n지금 등록(없어집니다)\n\(old.line)" }
        return text
    }
}

struct TrialView: View {
    @Bindable var model: Model
    @State private var copied = false
    var body: some View {
        Heading(title: "이제 써 보세요", text: "두 가지만 하면 됩니다. 다음부터는 기기에서 시작만 누르면 됩니다.")
        Card {
            Task(done: model.link == .connected, "기기에서 앱을 고르고 시작을 누르세요",
                 model.link == .connected ? "\(model.device?.name ?? "기기")와 연결됐습니다." : model.advice.text)
            Divider()
            Task(done: !model.heard.isEmpty, "AI에서 새 대화를 열고 이렇게 말하세요", model.heard.isEmpty ? nil : "AI가 이 앱의 도구를 불렀습니다.")
            HStack(alignment: .firstTextBaseline) {
                Text("“\(samplePrompt)”").font(.system(size: 14)).textSelection(.enabled).fixedSize(horizontal: false, vertical: true)
                Spacer()
                Button(copied ? "복사했습니다" : "복사") { copy(samplePrompt); copied = true }
            }
            .padding(.leading, 28)
        }
        HStack {
            Button("이전") { model.back() }
            Spacer()
            Button("마치기") { model.next() }.buttonStyle(Main()).keyboardShortcut(.defaultAction)
        }
        Note(text: "창을 닫아도 메뉴 막대에서 계속 동작합니다.")
    }

    struct Task: View {
        var done: Bool
        var title: String
        var text: String?
        init(done: Bool, _ title: String, _ text: String?) { self.done = done; self.title = title; self.text = text }
        var body: some View {
            HStack(alignment: .firstTextBaseline, spacing: 10) {
                Image(systemName: done ? "checkmark.circle.fill" : "circle").foregroundStyle(done ? Color.good : .secondary).frame(width: 18)
                VStack(alignment: .leading, spacing: 4) {
                    Text(title).font(.system(size: 14, weight: .semibold)).fixedSize(horizontal: false, vertical: true)
                    if let text { Text(text).font(.system(size: 13)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true) }
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityValue(done ? "됨" : "아직")
        }
    }
}

struct HomeView: View {
    @Bindable var model: Model
    @State private var removing: Device?
    var body: some View {
        if let device = model.device {
            Card {
                HStack(alignment: .firstTextBaseline) {
                    Image(systemName: model.symbol).font(.system(size: 20)).accessibilityHidden(true)
                    Text(device.name).font(.system(size: 18, weight: .bold)).accessibilityAddTraits(.isHeader)
                    Spacer()
                    if model.off { Button("다시 연결") { model.setOff(false) }.buttonStyle(Main()) }
                    else { Button("연결 끊기") { model.setOff(true) } }
                }
                Status(advice: model.advice)
                switch model.advice.help {
                case .check: Button("다시 확인") { model.check() }
                case .number: Button("번호 다시 입력") { model.addDevice() }.buttonStyle(Main())
                case .localNetwork: HStack { Button("로컬 네트워크 설정 열기") { Settings.localNetwork.open() }; Button("다시 확인") { model.check() } }
                case .tailscale: HStack { Button("Tailscale 열기") { Settings.tailscale() }; Button("다시 확인") { model.check() } }
                case .none, .turnOn: EmptyView()
                }
                if device.once { Note(text: "이번 세션만 연결합니다. 세션이 끝나면 이 기기를 잊습니다.") }
                Turns(model: model)
            }
            if !device.once { OutsideView(model: model, outside: model.outside) }
        }
        VStack(alignment: .leading, spacing: 10) {
            Text("저장한 기기").font(.system(size: 14, weight: .semibold)).accessibilityAddTraits(.isHeader)
            ForEach(model.devices) { device in
                HStack {
                    Button { model.choose(device.key) } label: {
                        Label(device.name, systemImage: device.key == model.chosen ? "largecircle.fill.circle" : "circle")
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(device.key == model.chosen ? .isSelected : [])
                    Spacer()
                    Text("\(device.added.formatted(date: .abbreviated, time: .omitted)) 연결").font(.system(size: 12)).foregroundStyle(.secondary)
                    Button("지우기") { removing = device }.accessibilityLabel("\(device.name) 지우기")
                }
            }
            Button("다른 기기 연결") { model.addDevice() }
        }
        VStack(alignment: .leading, spacing: 10) {
            Text("AI 프로그램").font(.system(size: 14, weight: .semibold)).accessibilityAddTraits(.isHeader)
            ProgramList(model: model)
        }
        .alert("‘\(removing?.name ?? "")’ 기기를 지울까요?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { device in
            Button("지우기", role: .destructive) { model.forget(device.key) }
            Button("취소", role: .cancel) {}
        } message: { _ in Text("다시 연결하려면 같은 Wi-Fi에서 번호를 새로 입력해야 합니다. 기기에도 이 Mac이 남아 있으니 기기의 ‘연결할 컴퓨터’에서도 지우세요.") }
    }
}

/// Turning on the way to a device that is somewhere else, and what it needs later.
struct OutsideView: View {
    var model: Model
    @Bindable var outside: Outside
    var body: some View {
        if outside.on || outside.working || failed != nil || !outside.later {
            Card {
                HStack(alignment: .firstTextBaseline) {
                    Label("밖에서도 쓰기", systemImage: "globe").font(.system(size: 15, weight: .semibold)).accessibilityAddTraits(.isHeader)
                    Spacer()
                    if outside.working { Button("취소") { outside.cancel() } }
                    else if outside.on { Button("끄기") { outside.turnOff() }.accessibilityLabel("밖에서도 쓰기 끄기") }
                }
                if outside.working {
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        ProgressView().controlSize(.small).accessibilityHidden(true)
                        Text(outside.words).font(.system(size: 13)).fixedSize(horizontal: false, vertical: true)
                    }
                    if outside.page != nil { Button("로그인 화면 다시 열기") { outside.openAgain() } }
                } else if let failed {
                    Note(text: outside.words, tone: .warning)
                    HStack {
                        if case .accounts = failed { Button("기기에서 다시 로그인") { outside.renewDevice() }.buttonStyle(Main()).disabled(!model.askable) }
                        else { Button("다시 켜기") { outside.turnOn() }.buttonStyle(Main()).disabled(!model.askable) }
                        if failed == .tailscaleOff || failed == .macLogin { Button("Tailscale 열기") { Settings.tailscale() } }
                    }
                    if !model.askable { needsDevice }
                } else if outside.on { state } else {
                    Text("기기가 집 밖의 Wi-Fi나 모바일 데이터에 있어도 이 Mac의 AI가 연결합니다. 처음 한 번 Tailscale에 로그인하며, 저장한 이 Mac만 들어갈 수 있습니다.")
                        .font(.system(size: 13)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                    HStack {
                        Button("켜기") { outside.turnOn() }.buttonStyle(Main()).disabled(!model.askable).accessibilityLabel("밖에서도 쓰기 켜기")
                        Button("나중에") { outside.notNow() }
                    }
                    if !model.askable { needsDevice }
                }
                forget
            }
            .onChange(of: outside.step) { if !outside.words.isEmpty { AccessibilityNotification.Announcement(outside.words).post() } }
        } else {
            HStack {
                Label("밖에서도 쓰기", systemImage: "globe").font(.system(size: 13))
                Spacer()
                Button("켜기") { outside.turnOn() }.disabled(!model.askable).accessibilityLabel("밖에서도 쓰기 켜기")
            }
            if !model.askable { needsDevice }
            forget
        }
    }

    private var failed: Outside.Problem? { if case .failed(let why) = outside.step { why } else { nil } }
    private var needsDevice: some View { Note(text: "기기와 이 Mac이 같은 Wi-Fi에 있고 기기에서 세션을 시작했을 때 켤 수 있습니다.") }

    @ViewBuilder private var forget: some View {
        if outside.left {
            Button("이 Mac의 Tailscale 등록 지우기") { outside.forgetPlace() }
        }
    }

    @ViewBuilder private var state: some View {
        if outside.mac.own, outside.page != nil {
            Note(text: "이 Mac의 Tailscale 로그인이 필요합니다.", tone: .warning)
            Button("이 Mac 로그인") { outside.openAgain() }.buttonStyle(Main())
        } else if outside.device.state == "off" {
            Note(text: "기기에서 꺼져 있습니다.", tone: .warning)
            Button("다시 켜기") { outside.turnOn() }.buttonStyle(Main()).disabled(!model.near)
        } else if outside.device.state == "login" {
            Note(text: "기기의 Tailscale 로그인이 필요합니다. 여기서 로그인할 수 있습니다.", tone: .warning)
            Button("기기 로그인") { outside.renewDevice() }.buttonStyle(Main()).disabled(!model.near)
        } else if !outside.sameAccount {
            Note(text: "이 Mac은 \(outside.mac.account), 기기는 \(outside.device.account) 계정입니다. 같은 계정이어야 밖에서 연결됩니다.", tone: .warning)
            Button("기기에서 다시 로그인") { outside.renewDevice() }.disabled(!model.askable)
        } else if let (mac, at) = outside.ending() {
            let day = at.formatted(.dateTime.locale(Locale(identifier: "ko_KR")).month().day())
            let over = at < Date()
            Note(text: "\(mac ? "이 Mac" : "기기")의 Tailscale 로그인이 \(over ? "끝났습니다" : "\(day)에 끝납니다"). \(mac && !outside.mac.own ? "Tailscale 앱에서 다시 로그인하세요." : "미리 다시 로그인하면 끊기지 않습니다.")", tone: .warning)
            if !mac { Button("기기 다시 로그인") { outside.renewDevice() }.disabled(!model.askable) }
            else if outside.mac.own { Button("이 Mac 다시 로그인") { outside.renewMac() } }
            else { Button("Tailscale 열기") { Settings.tailscale() } }
        } else {
            Text(outside.mac.account.isEmpty ? "켜져 있습니다. 기기에서 세션을 시작하면 어디서든 연결됩니다." : "켜져 있습니다. 기기에서 세션을 시작하면 어디서든 연결됩니다.\nTailscale 계정 \(outside.mac.account)")
                .font(.system(size: 13)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
        Text("기기에서도 막으려면 기기의 ‘연결할 컴퓨터’에서 끄세요.").font(.system(size: 12)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
    }
}

struct Status: View {
    var advice: Advice
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                Image(systemName: advice.tone == .good ? "checkmark.circle.fill" : advice.tone == .warning ? "exclamationmark.triangle.fill" : "circle.dotted").accessibilityHidden(true)
                Text(advice.title).fontWeight(.semibold)
            }
            .foregroundStyle(advice.tone == .good ? Color.good : advice.tone == .warning ? Color.warn : .primary)
            Text(advice.text).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
        }
        .font(.system(size: 14))
        .accessibilityElement(children: .combine)
    }
}

/// Which AI has its turn, and giving it to another one.
struct Turns: View {
    @Bindable var model: Model
    var body: some View {
        if model.clients.count > 1, !model.holder.isEmpty, !model.off {
            Divider()
            ForEach(model.clients) { c in
                HStack {
                    Text(model.speakerName(c.id)).font(.system(size: 13))
                    Spacer()
                    if c.id == model.holder { Text("쓰는 중").font(.system(size: 13)).foregroundStyle(Color.good) }
                    else { Button("넘기기") { model.handOver(c.id) }.accessibilityLabel("\(model.speakerName(c.id))에 넘기기") }
                }
            }
            Text("넘기면 지금 AI가 하던 일은 멈춥니다. 이미 기기에 전달된 동작은 되돌리지 않습니다.").font(.system(size: 12)).foregroundStyle(.secondary)
        }
    }
}

extension Model {
    /// The same sign in the window and in the menu bar.
    public var symbol: String {
        if off { return "iphone.gen3.slash" }
        return link == .connected ? "iphone.gen3.radiowaves.left.and.right" : "iphone.gen3"
    }
}

enum Settings: String {
    case wifi = "x-apple.systempreferences:com.apple.wifi-settings-extension"
    case localNetwork = "x-apple.systempreferences:com.apple.preference.security?Privacy_LocalNetwork"
    @MainActor static func tailscale() { NSWorkspace.shared.open(URL(fileURLWithPath: "/Applications/Tailscale.app")) }
    @MainActor func open() { if let url = URL(string: rawValue) { NSWorkspace.shared.open(url) } }
}

@MainActor func copy(_ text: String) {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(text, forType: .string)
}
