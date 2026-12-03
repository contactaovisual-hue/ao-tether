import AppKit
import Foundation
import ImageIO
import Security
import UniformTypeIdentifiers

struct DeliveryConfig: Codable {
    var mode = "off"          // off, sftp, ftps, ftp, folder
    var host = ""
    var port = 0
    var user = ""
    var dir = ""
    var client = ""
    var maxPx = 2000
    var quality = 85
    var auto = true
    var folderPath = ""
}

/// Mot de passe FTP dans le trousseau macOS.
enum Keychain {
    private static let service = "AO Tether Livraison"
    static func set(_ password: String) {
        let base: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: "serveur"]
        SecItemDelete(base as CFDictionary)
        var add = base
        add[kSecValueData as String] = Data(password.utf8)
        SecItemAdd(add as CFDictionary, nil)
    }
    static func get() -> String {
        let q: [String: Any] = [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service,
                                kSecAttrAccount as String: "serveur", kSecReturnData as String: true]
        var out: AnyObject?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let d = out as? Data else { return "" }
        return String(data: d, encoding: .utf8) ?? ""
    }
}

struct DeliveryError: Error, LocalizedError {
    let msg: String
    var errorDescription: String? { msg }
}

/// Livraison client : JPEG redimensionné → file d'envoi (avec reprises) → FTP/FTPS/SFTP ou dossier cloud synchronisé.
final class Delivery: ObservableObject {
    @Published var config = DeliveryConfig()
    @Published var sent = 0
    @Published var pendingCount = 0
    @Published var lastError = ""

    var logger: ((String) -> Void)?
    private let queue = DispatchQueue(label: "ao.delivery")
    private var timerStarted = false

    private let outbox: URL = {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let d = base.appendingPathComponent("AO Tether/outbox", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }()

    init() {
        if let d = UserDefaults.standard.data(forKey: "delivery_config"),
           let c = try? JSONDecoder().decode(DeliveryConfig.self, from: d) { config = c }
        refreshCount()
        startTimer()
    }

    func save(_ c: DeliveryConfig, password: String) {
        config = c
        if let d = try? JSONEncoder().encode(c) { UserDefaults.standard.set(d, forKey: "delivery_config") }
        Keychain.set(password)
    }

    var statusText: String {
        if config.mode == "off" { return "Envoi client : désactivé" }
        return "Envoi client : \(sent) envoyée(s) · \(pendingCount) en attente" + (lastError.isEmpty ? "" : " · en échec, nouvel essai automatique")
    }

    private func log(_ s: String) { logger?(s) }

    private func refreshCount() {
        let n = (try? FileManager.default.contentsOfDirectory(at: outbox, includingPropertiesForKeys: nil))?
            .filter { !$0.lastPathComponent.hasPrefix(".") }.count ?? 0
        DispatchQueue.main.async { self.pendingCount = n }
    }

    private func startTimer() {
        guard !timerStarted else { return }
        timerStarted = true
        func tick() {
            queue.asyncAfter(deadline: .now() + 15) { [weak self] in
                self?.flush()
                tick()
            }
        }
        tick()
    }

    /// Prépare le JPEG et le met en file d'envoi.
    func enqueue(_ src: URL) {
        let cfg = config
        guard cfg.mode != "off" else { return }
        queue.async { [weak self] in
            guard let self = self else { return }
            let base = src.deletingPathExtension().lastPathComponent
            var out = self.outbox.appendingPathComponent(base + ".jpg")
            if FileManager.default.fileExists(atPath: out.path) {
                out = self.outbox.appendingPathComponent("\(Int(Date().timeIntervalSince1970))_\(base).jpg")
            }
            let tmp = self.outbox.appendingPathComponent(".tmp_" + out.lastPathComponent)
            if self.makeJpeg(src: src, maxPx: cfg.maxPx, quality: Double(cfg.quality) / 100.0, out: tmp) {
                try? FileManager.default.moveItem(at: tmp, to: out)
            } else {
                try? FileManager.default.removeItem(at: tmp)
                self.log("Livraison : JPEG impossible pour \(src.lastPathComponent)")
            }
            self.flush()
        }
    }

    private func flush() {
        let cfg = config
        guard cfg.mode != "off" else { return }
        let pw = Keychain.get()
        let files = ((try? FileManager.default.contentsOfDirectory(
            at: outbox, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [])
            .filter { !$0.lastPathComponent.hasPrefix(".") }
            .sorted {
                let a = (try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                let b = (try? $1.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate) ?? .distantPast
                return a < b
            }
        for f in files {
            do {
                try send(f, cfg, pw)
                try? FileManager.default.removeItem(at: f)
                DispatchQueue.main.async { self.sent += 1; self.lastError = "" }
                log("Livraison : \(f.lastPathComponent) envoyée")
            } catch {
                DispatchQueue.main.async { self.lastError = error.localizedDescription }
                log("Livraison en échec (\(f.lastPathComponent)) : \(error.localizedDescription)")
                refreshCount()
                return
            }
            refreshCount()
        }
        refreshCount()
    }

    /// Envoie un petit fichier de test. Retourne nil si OK, sinon le message d'erreur.
    func test(_ cfg: DeliveryConfig, password: String, completion: @escaping (String?) -> Void) {
        queue.async {
            let f = FileManager.default.temporaryDirectory.appendingPathComponent("ao-tether-test.txt")
            try? "Test AO Tether \(Date())".write(to: f, atomically: true, encoding: .utf8)
            do {
                try self.send(f, cfg, password)
                DispatchQueue.main.async { completion(nil) }
            } catch {
                DispatchQueue.main.async { completion(error.localizedDescription) }
            }
        }
    }

    // MARK: JPEG

    private func makeJpeg(src: URL, maxPx: Int, quality: Double, out: URL) -> Bool {
        guard let s = CGImageSourceCreateWithURL(src as CFURL, nil) else { return false }
        let opts: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPx,
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(s, 0, opts as CFDictionary),
              let dest = CGImageDestinationCreateWithURL(out as CFURL, UTType.jpeg.identifier as CFString, 1, nil)
        else { return false }
        CGImageDestinationAddImage(dest, cg, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
        return CGImageDestinationFinalize(dest)
    }

    // MARK: envoi

    private func clean(_ s: String) -> String {
        s.trimmingCharacters(in: .whitespaces).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    }

    private func send(_ f: URL, _ cfg: DeliveryConfig, _ password: String) throws {
        switch cfg.mode {
        case "folder":
            guard !cfg.folderPath.isEmpty else { throw DeliveryError(msg: "Aucun dossier choisi") }
            var dest = URL(fileURLWithPath: cfg.folderPath)
            let sub = clean(cfg.client)
            if !sub.isEmpty { dest.appendPathComponent(sub, isDirectory: true) }
            try FileManager.default.createDirectory(at: dest, withIntermediateDirectories: true)
            let target = dest.appendingPathComponent(f.lastPathComponent)
            if FileManager.default.fileExists(atPath: target.path) { return }
            try FileManager.default.copyItem(at: f, to: target)
        case "ftp", "ftps", "sftp":
            try curlUpload(f, cfg, password)
        default:
            throw DeliveryError(msg: "Livraison désactivée")
        }
    }

    private func curlUpload(_ f: URL, _ cfg: DeliveryConfig, _ password: String) throws {
        let host = cfg.host.trimmingCharacters(in: .whitespaces)
        guard !host.isEmpty else { throw DeliveryError(msg: "Adresse du serveur manquante") }
        let sftp = cfg.mode == "sftp"
        let rawDir = cfg.dir.trimmingCharacters(in: .whitespaces)
        var comps = [clean(rawDir), clean(cfg.client)].filter { !$0.isEmpty }
        comps.append(f.lastPathComponent)
        let encoded = comps.joined(separator: "/").split(separator: "/", omittingEmptySubsequences: true)
            .map { String($0).addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? String($0) }
            .joined(separator: "/")
        let absolute = rawDir.hasPrefix("/")
        let path: String
        if sftp { path = absolute ? "/" + encoded : "/~/" + encoded }
        else { path = absolute ? "//" + encoded : "/" + encoded }
        let port = cfg.port > 0 ? ":\(cfg.port)" : ""
        let url = "\(sftp ? "sftp" : "ftp")://\(host)\(port)\(path)"

        var args = ["--fail", "--silent", "--show-error", "--connect-timeout", "15", "--max-time", "600",
                    "--ftp-create-dirs", "-T", f.path, url, "-K", "-"]
        if cfg.mode == "ftps" { args += ["--ssl-reqd", "--insecure"] }
        if sftp { args += ["--insecure"] }

        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/curl")
        p.arguments = args
        let inPipe = Pipe(), errPipe = Pipe()
        p.standardInput = inPipe
        p.standardError = errPipe
        p.standardOutput = Pipe()
        try p.run()
        func esc(_ s: String) -> String { s.replacingOccurrences(of: "\\", with: "\\\\").replacingOccurrences(of: "\"", with: "\\\"") }
        inPipe.fileHandleForWriting.write(Data("user = \"\(esc(cfg.user)):\(esc(password))\"\n".utf8))
        try? inPipe.fileHandleForWriting.close()
        let errData = errPipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        if p.terminationStatus != 0 {
            let msg = String(data: errData, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            throw DeliveryError(msg: msg.isEmpty ? "Échec de l'envoi (code \(p.terminationStatus))" : msg)
        }
    }
}
