import Foundation

/// What the owner reads about a state, and what helps. Kept apart from the views, so that no state is without words.
public struct Advice: Equatable {
    public enum Tone { case good, calm, warning }
    public enum Help: Equatable { case none, check, number, localNetwork, turnOn, tailscale }
    public var tone: Tone
    public var title: String
    public var text: String
    public var help = Help.none
}

public let appName = "Coredoit Android Use"
public let samplePrompt = "안드로이드에 연결해서 허용된 앱을 열고, 화면에 뭐가 보이는지 알려줘"

extension Model {
    public var advice: Advice {
        if off {
            return Advice(tone: .calm, title: "연결을 끊어 두었습니다", text: "AI가 기기를 볼 수도 누를 수도 없습니다. 기기의 세션은 기기에서 끝낼 때까지 그대로입니다.", help: .turnOn)
        }
        switch link {
        case .connected where way == "outside":
            let who = holder.isEmpty ? "" : "지금 기기를 쓰는 AI: \(speakerName(holder)). "
            return Advice(tone: .good, title: "밖에서 연결됨", text: who + "기기가 다른 망에 있어 조금 느리고, 기기의 모바일 데이터를 쓸 수 있습니다. 이번 세션에 쓴 데이터: \(Self.amount(outside.used))")
        case .connected:
            return Advice(tone: .good, title: "연결됨", text: holder.isEmpty ? "AI에게 바로 부탁하면 됩니다." : "지금 기기를 쓰는 AI: \(speakerName(holder))")
        case .held:
            return Advice(tone: .warning, title: "다른 컴퓨터가 쓰는 중", text: "이 Mac에서 쓰려면 기기에서 세션을 끝내고 다시 시작하세요.", help: .check)
        case .notSaved:
            return Advice(tone: .warning, title: "기기가 이 Mac을 모릅니다", text: "기기에서 이 Mac을 지웠거나 30일 동안 쓰지 않았습니다. 번호를 다시 입력하면 연결됩니다.", help: .number)
        case .wrongDevice:
            return Advice(tone: .warning, title: "저장한 기기가 아닙니다", text: "같은 Wi-Fi에서 다른 기기가 답해 연결하지 않았습니다. 저장한 기기에서 세션을 시작했는지 확인하세요. 그 기기의 앱을 지웠다가 다시 설치했다면 번호를 다시 입력해야 합니다.", help: .check)
        case .updateDevice:
            return Advice(tone: .warning, title: "기기의 앱이 오래됐습니다", text: "기기의 \(appName)를 새 버전으로 바꾸세요.", help: .check)
        case .updateComputer:
            return Advice(tone: .warning, title: "이 앱이 오래됐습니다", text: "Mac의 \(appName)를 새 버전으로 바꾸세요.", help: .check)
        case .noSession:
            return Advice(tone: .calm, title: "세션을 기다리는 중", text: "기기의 Coredoit에서 앱을 고르고 시작하세요. 전에 쓴 적이 있으면 ‘지난 설정으로 시작’ 한 번이면 됩니다.")
        case .away, .looking:
            if refused {
                return Advice(tone: .warning, title: "로컬 네트워크가 막혀 있습니다", text: "시스템 설정의 개인정보 보호 및 보안 → 로컬 네트워크에서 \(appName)를 켜세요.", help: .localNetwork)
            }
            if link == .away, announced {
                return Advice(tone: .warning, title: "기기가 보이지만 답하지 않습니다", text: "로컬 네트워크 허용이 켜져 있는지, 기기와 이 Mac이 같은 Wi-Fi인지 확인하세요. 방금 세션이 끝났다면 잠시 뒤 사라집니다.", help: .localNetwork)
            }
            if link == .away, let words = farAway { return words }
            return Advice(tone: .calm, title: "세션을 기다리는 중", text: "기기의 Coredoit에서 ‘지난 설정으로 시작’을 누르세요. 기기와 이 Mac이 같은 Wi-Fi에 있어야 합니다.\(outside.on ? "" : " 집 밖에서 쓰려면 같은 Wi-Fi에 있을 때 ‘밖에서도 쓰기’를 켜 두세요.")", help: link == .away ? .check : .none)
        }
    }

    /// What keeps a device in another network away, when the owner wants to reach it there.
    private var farAway: Advice? {
        guard outside.on, device?.outside != nil else { return nil }
        let there = "기기가 같은 Wi-Fi에 없습니다. "
        switch why {
        case "tailscale_off":
            return Advice(tone: .warning, title: "이 Mac의 Tailscale이 꺼져 있습니다", text: there + "Tailscale을 켜면 밖에 있는 기기에 연결됩니다.", help: .tailscale)
        case "logged_out":
            return Advice(tone: .warning, title: "이 Mac의 Tailscale에 로그인하세요", text: there + "Tailscale에 로그인하면 밖에 있는 기기에 연결됩니다.", help: .tailscale)
        case "other_account":
            return Advice(tone: .warning, title: "기기가 이 Mac의 Tailscale에 없습니다", text: there + "이 Mac의 Tailscale 계정은 \(outside.mac.account.isEmpty ? "알 수 없음" : outside.mac.account)입니다. 기기도 같은 계정이어야 합니다. Tailscale에서 계정을 바꾸었거나 기기를 지웠다면, 같은 Wi-Fi에서 ‘밖에서도 쓰기’를 다시 켜세요.", help: .check)
        case "login_over":
            return Advice(tone: .warning, title: "기기의 Tailscale 로그인이 끝났습니다", text: there + "기기의 Coredoit → ‘밖에서도 쓰기’에서 다시 로그인하세요.", help: .check)
        default:
            return Advice(tone: .calm, title: "세션을 기다리는 중", text: "기기에서 세션을 시작하면 같은 Wi-Fi에서도, 밖에서도 연결됩니다. 이미 시작했다면 기기가 인터넷에 연결돼 있는지 확인하세요.", help: .check)
        }
    }

    nonisolated static func amount(_ bytes: Int64) -> String {
        bytes < 100_000 ? "0.1MB 미만" : String(format: "%.1fMB", Double(bytes) / 1_000_000)
    }

    /// What the last number led to, or nil.
    public var pinTrouble: String? {
        switch pairing {
        case .open, .checking: return nil
        case .stopped:
            return "세 번 틀려 멈췄습니다. 기기에 새 번호가 나와 있는지 보고 다시 시작하세요."
        case .failed(let why):
            switch why {
            case .wrong(let left):
                return left > 0 ? "번호가 다릅니다. 이 번호로 \(left)번 더 입력할 수 있습니다." : "번호가 다릅니다. 기기에 나온 새 번호를 입력하세요."
            case .closed: return "기기가 번호를 받지 않습니다. 기기에 번호가 보이는지 확인하세요. 보이지 않거나 계속 안 되면 창을 닫고 ‘컴퓨터 연결’을 다시 누르세요."
            case .full: return "번호는 맞지만 기기에 저장한 컴퓨터가 이미 3대입니다. 기기의 ‘연결할 컴퓨터’에서 하나를 지운 뒤 새 번호를 입력하세요."
            case .device: return "번호는 맞지만 기기가 이 Mac을 저장하지 못했습니다. 기기의 저장 공간을 확인하고 다시 시도하세요."
            case .unsure: return "번호는 맞았는데 마지막 답이 오지 않았습니다. 기기의 목록에 이 Mac이 있으면 지우고, 새 번호로 다시 연결하세요."
            case .notKept: return "기기는 이 Mac을 저장했지만 이 Mac이 기기를 저장하지 못했습니다. Mac의 저장 공간을 확인한 뒤 기기에서 새 번호를 받아 다시 연결하세요."
            case .away: return "기기에 연결되지 않습니다. 기기의 번호 화면이 열려 있는지, 같은 Wi-Fi인지 확인하세요."
            case .broken: return "확인하는 중에 연결이 끊겼습니다. 기기에 보이는 번호를 확인하고 다시 입력하세요."
            case .updateDevice: return "기기의 앱이 오래돼 연결할 수 없습니다. 기기의 \(appName)를 새 버전으로 바꾸세요."
            case .updateComputer: return "이 앱이 오래돼 연결할 수 없습니다. Mac의 \(appName)를 새 버전으로 바꾸세요."
            }
        }
    }

    /// Said with every wrong number: here the number looks the same whether it was mistyped or somebody answered for the device.
    public var pinWarning: String? {
        switch pairing {
        case .stopped, .failed(.wrong): return "기기 화면에도 ‘번호가 맞지 않았습니다’가 보여야 합니다. 보이지 않으면 다른 기기가 대신 답한 것일 수 있으니 그만두고, 휴대폰 핫스팟처럼 다른 Wi-Fi에서 연결하세요."
        default: return nil
        }
    }

    public var search: String {
        let ready = candidates.filter { $0.state == .ready }
        if refused { return "macOS가 로컬 네트워크를 막고 있어 기기를 찾을 수 없습니다." }
        if pairing == .checking { return "번호를 확인하고 있습니다" }
        if let target { return "기기를 찾았습니다 · \(Self.shown(target))" }
        if ready.count > 1 { return "기기가 여러 대 보입니다. 기기 화면의 ‘이 기기 주소’와 같은 것을 고르세요." }
        if let picked, !ready.isEmpty { return "\(Self.shown(picked))에는 아직 연결되지 않습니다. 찾은 기기를 눌러 고를 수도 있습니다." }
        if candidates.contains(where: { $0.state == .updateDevice }) { return "기기의 앱이 오래됐습니다. 새 버전으로 바꾸세요." }
        if candidates.contains(where: { $0.state == .updateComputer }) { return "이 앱이 오래됐습니다. 새 버전으로 바꾸세요." }
        if candidates.contains(where: { $0.state == .checking }) { return "기기에 연결하고 있습니다" }
        if !candidates.isEmpty { return "기기가 보이지만 연결되지 않습니다" }
        return pin.count == 6 ? "기기를 찾으면 바로 확인합니다" : "기기를 찾고 있습니다"
    }

    /// The port is only worth showing when it is not the usual one.
    public nonisolated static func shown(_ addr: String) -> String { addr.hasSuffix(":28471") ? String(addr.dropLast(6)) : addr }

    public func speakerName(_ id: String) -> String {
        guard let i = clients.firstIndex(where: { $0.id == id }) else { return "AI" }
        func plain(_ c: News.AI) -> String { programs.first { $0.program.speaker == c.name }?.program.name ?? c.name }
        let name = plain(clients[i])
        let same = clients[..<i].filter { plain($0) == name }.count
        return same == 0 ? name : "\(name) \(same + 1)"
    }
}

extension Registration {
    public var words: String {
        switch self {
        case .absent: "이 Mac에서 찾지 못했습니다"
        case .none: "아직 추가하지 않았습니다"
        case .current: "추가됨"
        case .moved: "앱의 위치가 바뀌어 다시 추가해야 합니다"
        case .bridge: "이전 연결 프로그램이 등록돼 있습니다"
        case .other: "같은 이름의 다른 등록이 있습니다"
        case .unreadable: "설정을 읽지 못했습니다"
        }
    }
    public var old: Entry? {
        switch self {
        case .moved(let e), .bridge(let e), .other(let e): e
        default: nil
        }
    }
}

extension Model.Fault {
    public var words: (title: String, text: String) {
        switch self {
        case .locked: ("저장한 연결을 읽을 수 없습니다", "이 Mac의 열쇠와 저장한 기기는 이 Mac에서만 풀리는 파일에 있습니다. 다른 Mac에서 옮겨 왔다면 풀리지 않습니다. 다시 시도해도 같으면 새로 시작하고, 기기마다 번호를 한 번씩 다시 입력하세요.")
        case .otherCopy: ("이미 실행 중입니다", "다른 위치의 \(appName)가 실행되고 있습니다. 메뉴 막대에서 그 앱을 종료한 뒤 다시 시도하세요.")
        case .engine: ("연결 프로그램이 멈췄습니다", "다시 시도해도 같으면 앱을 새로 설치하세요.")
        case .folder: ("준비 폴더를 쓸 수 없습니다", "홈 폴더의 Library/Application Support/Coredoit/run 폴더를 이 사용자만 열 수 있어야 합니다.")
        }
    }
}

extension Outside {
    /// What happens now, or what the owner does next.
    public var words: String {
        switch step {
        case .idle: return ""
        case .mac: return "이 Mac의 Tailscale을 확인하고 있습니다."
        case .device: return "기기를 Tailscale에 연결하고 있습니다."
        case .login: return "브라우저에 열린 Tailscale 화면에서 로그인하세요. 연결하려는 기기 이름이 \(macDone ? "coredoit-use" : "coredoit-mac")인지 확인하세요. 끝나면 저절로 이어집니다."
        case .approval: return "Tailscale 관리 화면에서 새 기기를 승인해야 합니다. 승인하면 저절로 이어집니다."
        case .trying: return "밖에서 연결되는지 확인하고 있습니다."
        case .failed(let why):
            switch why {
            case .tailscaleOff: return "이 Mac의 Tailscale이 꺼져 있습니다. Tailscale을 켠 뒤 다시 켜세요."
            case .macLogin: return "이 Mac의 Tailscale에 로그인되어 있지 않습니다. Tailscale 앱에서 로그인한 뒤 다시 켜세요."
            case .mac: return "이 Mac에서 Tailscale 연결을 시작하지 못했습니다. 다시 켜도 같으면 이 앱을 종료했다가 여세요."
            case .accounts(let mac, let device): return "두 기기의 Tailscale 계정이 다릅니다. 이 Mac은 \(mac), 기기는 \(device)입니다. 기기에서 이 Mac과 같은 계정으로 다시 로그인하세요."
            case .device: return "기기에서 Tailscale 연결을 시작하지 못했습니다. 기기가 인터넷에 연결돼 있는지 확인하세요. 세션이 끝났다면 다시 시작한 뒤 켜세요."
            case .updateDevice: return "기기의 앱이 오래돼 켤 수 없습니다. 기기의 \(appName)를 새 버전으로 바꾸세요."
            case .away: return "기기와 연결이 끊겼습니다. 기기에서 세션을 시작한 뒤 다시 켜세요."
            case .silent: return "켰지만 Tailscale로는 아직 기기에 닿지 않습니다. 잠시 뒤 다시 켜세요."
            case .time: return "시간이 지나 멈췄습니다. 다시 켜면 처음부터 이어집니다."
            }
        }
    }
}
