import AppKit
import Foundation
import ImageCaptureCore

struct PendingFile: Identifiable, Hashable {
    let url: URL
    let size: Int64
    var id: String { url.lastPathComponent }
    var name: String { url.lastPathComponent }
}

enum LinkState { case idle, working, ready, error }

final class Model: NSObject, ObservableObject, ICDeviceBrowserDelegate, ICCameraDeviceDelegate {
    @Published var state: LinkState = .idle
    @Published var title = "Boîtier non connecté"
    @Published var detail = "Branche l'A7 III en USB-C.\nSur le boîtier : Configuration → Connexion USB → PC Remote."
    @Published var frame: NSImage?
    @Published var infoMain = "f/—   —   ISO —   EV —"
    @Published var infoSub = ""
    @Published var pending: [PendingFile] = []
    @Published var selected: Set<String> = []
    @Published var history: [String] = []
    @Published var logText = ""

    var delivery: Delivery?
    private var browser: ICDeviceBrowser?
    private var camera: ICCameraDevice?
    private var running = false
    private var logLines: [String] = []
    private var fps = 0.0
    private let timeFmt: DateFormatter = {
        let f = DateFormatter(); f.dateFormat = "HH:mm:ss"; return f
    }()

    let pendingDir: URL = {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let d = base.appendingPathComponent("AO Tether/pending", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }()

    let importDir: URL = {
        let base = FileManager.default.urls(for: .picturesDirectory, in: .userDomainMask)[0]
        let d = base.appendingPathComponent("AO Tether", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }()

    private func ui(_ f: @escaping () -> Void) { DispatchQueue.main.async(execute: f) }

    // MARK: démarrage

    func start() {
        refreshPending()
        history = UserDefaults.standard.stringArray(forKey: "mac_history") ?? []
        let b = ICDeviceBrowser()
        b.delegate = self
        let mask = ICDeviceTypeMask.camera.rawValue | ICDeviceLocationTypeMask.local.rawValue
        b.browsedDeviceTypeMask = ICDeviceTypeMask(rawValue: mask)!
        b.start()
        browser = b
        log("Recherche du boîtier…")
    }

    func retry() {
        running = false
        camera?.requestCloseSession()
        camera = nil
        browser?.stop()
        browser?.start()
        setState(.working, "Recherche du boîtier…", "")
    }

    func log(_ s: String) {
        let line = timeFmt.string(from: Date()) + "  " + s
        ui {
            self.logLines.append(line)
            if self.logLines.count > 300 { self.logLines.removeFirst() }
            self.logText = self.logLines.suffix(40).joined(separator: "\n")
        }
    }

    func copyLog() {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(logLines.joined(separator: "\n"), forType: .string)
    }

    private func setState(_ s: LinkState, _ t: String, _ d: String) {
        ui { self.state = s; self.title = t; self.detail = d }
    }

    // MARK: ICDeviceBrowserDelegate

    func deviceBrowser(_ browser: ICDeviceBrowser, didAdd device: ICDevice, moreComing: Bool) {
        guard let cam = device as? ICCameraDevice, camera == nil else { return }
        log("Appareil détecté : \(cam.name ?? "?")")
        camera = cam
        cam.delegate = self
        setState(.working, "Ouverture de la session…", "")
        cam.requestOpenSession()
    }

    func deviceBrowser(_ browser: ICDeviceBrowser, didRemove device: ICDevice, moreGoing: Bool) {
        if device === camera {
            running = false
            camera = nil
            setState(.idle, "Boîtier débranché", "Rebranche le câble USB-C.")
        }
    }

    // MARK: ICDeviceDelegate / ICCameraDeviceDelegate

    func didRemove(_ device: ICDevice) {
        running = false
        camera = nil
        setState(.idle, "Boîtier débranché", "Rebranche le câble USB-C.")
    }

    func device(_ device: ICDevice, didOpenSessionWithError error: Error?) {
        if let error = error {
            log("Session refusée : \(error.localizedDescription)")
            setState(.error, "Impossible d'ouvrir le boîtier", error.localizedDescription)
            return
        }
        log("Session ICC ouverte")
        guard !running, let cam = camera else { return }
        running = true
        Task { await self.runWorker(cam) }
    }

    func device(_ device: ICDevice, didCloseSessionWithError error: Error?) {}
    func deviceDidBecomeReady(_ device: ICDevice) {}
    func deviceDidBecomeReady(withCompleteContentCatalog device: ICCameraDevice) {}
    func cameraDevice(_ camera: ICCameraDevice, didReceivePTPEvent eventData: Data) {}
    func cameraDevice(_ camera: ICCameraDevice, didAdd items: [ICCameraItem]) {}
    func cameraDevice(_ camera: ICCameraDevice, didRemove items: [ICCameraItem]) {}
    func cameraDevice(_ camera: ICCameraDevice, didRenameItems items: [ICCameraItem]) {}
    func cameraDeviceDidChangeCapability(_ camera: ICCameraDevice) {}
    func cameraDevice(_ camera: ICCameraDevice, didReceiveThumbnail thumbnail: CGImage?, for item: ICCameraItem, error: Error?) {}
    func cameraDevice(_ camera: ICCameraDevice, didReceiveMetadata metadata: [AnyHashable: Any]?, for item: ICCameraItem, error: Error?) {}
    func cameraDevice(_ camera: ICCameraDevice, didCompleteDeleteFilesWithError error: Error?) {}
    func cameraDeviceDidRemoveAccessRestriction(_ device: ICDevice) {}
    func cameraDeviceDidEnableAccessRestriction(_ device: ICDevice) {}

    // MARK: boucle principale

    private func runWorker(_ cam: ICCameraDevice) async {
        let transport = IccTransport(device: cam) { [weak self] in self?.log($0) }
        let sony = SonyCamera(transport: transport) { [weak self] in self?.log($0) }
        do {
            setState(.working, "Connexion au boîtier…", "")
            try await sony.connect()
            setState(.ready, "Connecté : \(sony.model)", "Le moniteur démarre. Les photos prises arrivent dans la liste d'attente.")
            showInfo(sony)

            var lastProps = Date()
            var fpsStart = Date()
            var fpsCount = 0
            var liveFails = 0
            var errors = 0
            while running {
                do {
                    if Date().timeIntervalSince(lastProps) > 1.5 {
                        lastProps = Date()
                        try await sony.refreshProps()
                        showInfo(sony)
                        try await receiveShots(sony)
                    }
                    if let jpg = try await sony.liveView(), let img = NSImage(data: jpg) {
                        liveFails = 0
                        ui { self.frame = img }
                        fpsCount += 1
                        let dt = Date().timeIntervalSince(fpsStart)
                        if dt >= 2 { fps = Double(fpsCount) / dt; fpsCount = 0; fpsStart = Date() }
                    } else {
                        liveFails += 1
                        if liveFails == 30 { log("Live view indisponible (code 0x\(String(sony.lastLiveCode, radix: 16)))") }
                        if liveFails == 60 {
                            setState(.ready, "Connecté : \(sony.model)", "Pas d'image en direct. Reste en mode photo (pas en lecture ni dans les menus).")
                        }
                        try await Task.sleep(nanoseconds: liveFails < 30 ? 8_000_000 : 300_000_000)
                    }
                    errors = 0
                } catch {
                    errors += 1
                    log("Erreur (\(errors)/6) : \(error.localizedDescription)")
                    if errors >= 6 { throw error }
                    try await Task.sleep(nanoseconds: 400_000_000)
                }
            }
        } catch {
            log("Arrêt : \(error.localizedDescription)")
            setState(.error, "Connexion interrompue", error.localizedDescription)
        }
        running = false
    }

    private func showInfo(_ c: SonyCamera) {
        let main = [fmtF(c.prop(0x5007)), fmtShutter(c.prop(0xD20D)), fmtIso(c.prop(0xD21E)), fmtEv(c.prop(0x5010))]
            .joined(separator: "   ")
        let bat = c.prop(0xD218).map { String($0) } ?? "—"
        var sub = "Batterie : \(bat)   ·   Live : \(c.prop(0xD221).map { String($0) } ?? "—")"
        if fps > 0 { sub += "   ·   " + String(format: "%.1f", fps) + " i/s" }
        ui { self.infoMain = main; self.infoSub = sub }
    }

    private func fmtF(_ v: Int64?) -> String {
        guard let v = v, v > 0, v != 0xFFFF else { return "f/—" }
        return "f/" + String(format: "%.1f", Double(v) / 100.0)
    }
    private func fmtShutter(_ v: Int64?) -> String {
        guard let v = v, v != 0 else { return "—" }
        let num = (v >> 16) & 0xFFFF, den = v & 0xFFFF
        if den <= 1 { return "\(num)\"" }
        return num == 1 ? "1/\(den)" : "\(num)/\(den)"
    }
    private func fmtIso(_ v: Int64?) -> String {
        guard let v = v else { return "ISO —" }
        let iso = v & 0xFFFFFF
        return iso == 0xFFFFFF ? "ISO AUTO" : "ISO \(iso)"
    }
    private func fmtEv(_ v: Int64?) -> String {
        guard let v = v else { return "EV —" }
        return "EV " + String(format: "%+.1f", Double(v) / 1000.0)
    }

    private func receiveShots(_ sony: SonyCamera) async throws {
        var guardN = 0
        while running && sony.shotWaiting() && guardN < 30 {
            guardN += 1
            setState(.working, "Réception d'une photo…", "")
            let f = try await sony.fetchShot(into: pendingDir)
            if let f = f {
                log("Photo en attente : \(f.lastPathComponent)")
                ui { self.refreshPending() }
                if let d = delivery, d.config.auto { d.enqueue(f) }
            }
            try await sony.refreshProps()
            if f == nil { break }
        }
        if guardN > 0 { setState(.ready, "Connecté : \(sony.model)", "Photo reçue : elle est dans la liste d'attente.") }
    }

    // MARK: liste d'attente et import

    func refreshPending() {
        let urls = (try? FileManager.default.contentsOfDirectory(
            at: pendingDir, includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey])) ?? []
        let files = urls.filter { !$0.lastPathComponent.hasPrefix(".") }.map { u -> (PendingFile, Date) in
            let v = try? u.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
            return (PendingFile(url: u, size: Int64(v?.fileSize ?? 0)), v?.contentModificationDate ?? .distantPast)
        }.sorted { $0.1 > $1.1 }.map { $0.0 }
        pending = files
        selected = selected.intersection(Set(files.map { $0.id }))
    }

    func toggleSelectAll() {
        if selected.count == pending.count { selected.removeAll() } else { selected = Set(pending.map { $0.id }) }
    }

    func importSelected() { importFiles(pending.filter { selected.contains($0.id) }) }
    func importAll() { importFiles(pending) }

    func importFiles(_ files: [PendingFile]) {
        var ok = 0
        for f in files {
            var dest = importDir.appendingPathComponent(f.name)
            if FileManager.default.fileExists(atPath: dest.path) {
                dest = importDir.appendingPathComponent("\(Int(Date().timeIntervalSince1970))_\(f.name)")
            }
            do {
                try FileManager.default.moveItem(at: f.url, to: dest)
                ok += 1
                let fmt = DateFormatter(); fmt.dateFormat = "dd/MM HH:mm"
                history.insert("\(f.name)   ·   \(fmt.string(from: Date()))", at: 0)
            } catch {
                log("Import échoué : \(f.name) (\(error.localizedDescription))")
            }
        }
        history = Array(history.prefix(60))
        UserDefaults.standard.set(history, forKey: "mac_history")
        refreshPending()
        log("\(ok) photo(s) importée(s) dans \(importDir.path)")
    }

    func deleteSelected() {
        for f in pending where selected.contains(f.id) { try? FileManager.default.removeItem(at: f.url) }
        selected.removeAll()
        refreshPending()
    }

    func openImportFolder() { NSWorkspace.shared.open(importDir) }
}
