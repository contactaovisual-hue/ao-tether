import Foundation
import ImageCaptureCore

struct PtpError: Error, LocalizedError {
    let msg: String
    var errorDescription: String? { msg }
}

struct PtpResponse {
    var code: UInt16
    var data: Data
    var ok: Bool { code == 0x2001 }
    var hex: String { "0x" + String(code, radix: 16) }
}

/// Lecteur d'octets PTP (petit-boutiste).
final class Reader {
    let b: [UInt8]
    var pos = 0
    init(_ d: Data) { b = [UInt8](d) }
    var remaining: Int { b.count - pos }

    private func need(_ n: Int) throws {
        if n < 0 || pos + n > b.count { throw PtpError(msg: "Données trop courtes") }
    }
    func u8() throws -> UInt8 { try need(1); defer { pos += 1 }; return b[pos] }
    func u16() throws -> UInt16 { try need(2); defer { pos += 2 }; return UInt16(b[pos]) | UInt16(b[pos + 1]) << 8 }
    func u32() throws -> UInt32 {
        try need(4); defer { pos += 4 }
        return UInt32(b[pos]) | UInt32(b[pos + 1]) << 8 | UInt32(b[pos + 2]) << 16 | UInt32(b[pos + 3]) << 24
    }
    func u64() throws -> UInt64 {
        let lo = UInt64(try u32()); let hi = UInt64(try u32())
        return lo | hi << 32
    }
    func skip(_ n: Int) throws { try need(n); pos += n }
    func string() throws -> String {
        let n = Int(try u8())
        var u: [UInt16] = []
        for _ in 0..<n { u.append(try u16()) }
        return String(decoding: u.filter { $0 != 0 }, as: UTF16.self)
    }
    func u16Array() throws -> [UInt16] {
        let n = Int(try u32())
        try need(n * 2)
        var r: [UInt16] = []
        for _ in 0..<n { r.append(try u16()) }
        return r
    }
    func peek16() -> Int {
        guard pos + 2 <= b.count else { return -1 }
        return Int(b[pos]) | Int(b[pos + 1]) << 8
    }
}

private func le32(_ d: Data, _ o: Int) -> UInt32 {
    let a = [UInt8](d)
    return UInt32(a[o]) | UInt32(a[o + 1]) << 8 | UInt32(a[o + 2]) << 16 | UInt32(a[o + 3]) << 24
}

private func le16(_ d: Data, _ o: Int) -> UInt16 {
    let a = [UInt8](d)
    return UInt16(a[o]) | UInt16(a[o + 1]) << 8
}

/// Garantit qu'une continuation n'est reprise qu'une seule fois (réponse ou délai dépassé).
private final class Once: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    func take() -> Bool {
        lock.lock(); defer { lock.unlock() }
        if done { return false }
        done = true
        return true
    }
}

/// Envoie des commandes PTP brutes au boîtier via ImageCaptureCore.
final class IccTransport {
    let device: ICCameraDevice
    private var tid: UInt32 = 0
    private let log: (String) -> Void

    init(device: ICCameraDevice, log: @escaping (String) -> Void) {
        self.device = device
        self.log = log
    }

    private func isResponse(_ x: Data) -> Bool {
        x.count >= 12 && x.count % 4 == 0 && le32(x, 0) == UInt32(x.count) && le16(x, 4) == 3
    }

    func transaction(_ op: UInt16, _ params: [UInt32] = [], timeout: TimeInterval = 8) async throws -> PtpResponse {
        tid += 1
        var cmd = Data()
        func put32(_ v: UInt32) { var x = v.littleEndian; cmd.append(Data(bytes: &x, count: 4)) }
        func put16(_ v: UInt16) { var x = v.littleEndian; cmd.append(Data(bytes: &x, count: 2)) }
        put32(UInt32(12 + 4 * params.count))
        put16(1)
        put16(op)
        put32(tid)
        for p in params { put32(p) }
        let command = cmd

        let (a, b, err): (Data, Data, Error?) = await withCheckedContinuation { cont in
            let once = Once()
            device.requestSendPTPCommand(command, outData: nil) { x, y, e in
                if once.take() { cont.resume(returning: (x, y, e)) }
            }
            DispatchQueue.global().asyncAfter(deadline: .now() + timeout) {
                if once.take() {
                    cont.resume(returning: (Data(), Data(), PtpError(msg: "Délai dépassé (commande 0x\(String(op, radix: 16)))")))
                }
            }
        }
        if let err = err { throw PtpError(msg: err.localizedDescription) }

        var code: UInt16 = 0x2001
        var payload = Data()
        if isResponse(a) {
            code = le16(a, 6); payload = b
        } else if isResponse(b) {
            code = le16(b, 6); payload = a
        } else if !a.isEmpty || !b.isEmpty {
            payload = a.isEmpty ? b : a
        } else if op != 0x1002 {
            throw PtpError(msg: "Réponse vide (commande 0x\(String(op, radix: 16)))")
        }
        // Retire l'en-tête de conteneur de données s'il est présent.
        if payload.count >= 12, le16(payload, 4) == 2, le32(payload, 0) == UInt32(payload.count) {
            payload = payload.subdata(in: 12..<payload.count)
        }
        return PtpResponse(code: code, data: payload)
    }
}

struct Prop {
    let code: UInt16
    let type: UInt16
    let current: Int64
    let values: [Int64]
}

/// Protocole Sony « PC Remote » (extensions PTP 0x92xx), identique à la version Android.
final class SonyCamera {
    private let t: IccTransport
    private let log: (String) -> Void
    private let hShot: UInt32 = 0xFFFFC001
    private let hLive: UInt32 = 0xFFFFC002

    var model = ""
    var props: [UInt16: Prop] = [:]
    var lastLiveCode: UInt16 = 0

    init(transport: IccTransport, log: @escaping (String) -> Void) {
        self.t = transport
        self.log = log
    }

    func connect() async throws {
        let di = try await t.transaction(0x1001)
        guard di.ok, !di.data.isEmpty else { throw PtpError(msg: "GetDeviceInfo refusé (\(di.hex))") }
        let rd = Reader(di.data)
        _ = try rd.u16(); _ = try rd.u32(); _ = try rd.u16(); _ = try rd.string(); _ = try rd.u16()
        let ops = try rd.u16Array()
        for _ in 0..<4 { _ = try rd.u16Array() }
        let manufacturer = try rd.string()
        model = try rd.string()
        log("Boîtier : \(manufacturer) \(model) (\(ops.count) opérations)")
        if !ops.contains(0x9201) { throw PtpError(msg: "Le boîtier n'est pas en mode PC Remote (Configuration → Connexion USB → PC Remote).") }

        let os = try await t.transaction(0x1002, [1])
        log("OpenSession : \(os.hex)")
        if !os.ok && os.code != 0x201E { throw PtpError(msg: "OpenSession refusé (\(os.hex))") }

        try await step("SDIO_Connect 1", 0x9201, [1, 0, 0])
        try await step("SDIO_Connect 2", 0x9201, [2, 0, 0])
        var ext = try await t.transaction(0x9202, [0xC8])
        log("SDIO_GetExtDeviceInfo(0xC8) : \(ext.hex), \(ext.data.count) octets")
        if !ext.ok {
            ext = try await t.transaction(0x9202, [0x12C])
            log("SDIO_GetExtDeviceInfo(0x12C) : \(ext.hex), \(ext.data.count) octets")
        }
        try await step("SDIO_Connect 3", 0x9201, [3, 0, 0])
        try await refreshProps()
        log("Connexion terminée, \(props.count) propriétés lues")
    }

    private func step(_ name: String, _ op: UInt16, _ params: [UInt32]) async throws {
        let r = try await t.transaction(op, params)
        log("\(name) : \(r.hex)")
        if !r.ok { throw PtpError(msg: "\(name) refusé (\(r.hex))") }
    }

    // MARK: propriétés (0x9209)

    private func valueSize(_ type: Int) -> Int {
        switch type {
        case 1, 2: return 1
        case 3, 4: return 2
        case 5, 6: return 4
        case 7, 8: return 8
        case 9, 10: return 16
        default: return 0
        }
    }

    private func readValue(_ rd: Reader, _ type: Int) throws -> Int64 {
        if type == 0xFFFF { _ = try rd.string(); return 0 }
        if type & 0x4000 != 0 {
            let elem = valueSize(type & 0x3FFF)
            let n = Int(try rd.u32())
            if elem == 0 || n * elem > rd.remaining { throw PtpError(msg: "Tableau de propriété invalide") }
            try rd.skip(n * elem)
            return 0
        }
        switch valueSize(type) {
        case 1:
            var v = Int64(try rd.u8())
            if type == 1 && v > 127 { v -= 256 }
            return v
        case 2:
            var v = Int64(try rd.u16())
            if type == 3 && v > 32767 { v -= 65536 }
            return v
        case 4:
            var v = Int64(try rd.u32())
            if type == 5 && v > 0x7FFF_FFFF { v -= 0x1_0000_0000 }
            return v
        case 8:
            return Int64(bitPattern: try rd.u64())
        case 16:
            try rd.skip(16); return 0
        default:
            throw PtpError(msg: "Type de propriété inconnu 0x\(String(type, radix: 16))")
        }
    }

    private func parseRecord(_ rd: Reader, twoLists: Bool) throws -> Prop {
        let code = try rd.u16()
        let type = Int(try rd.u16())
        _ = try rd.u8(); _ = try rd.u8()
        _ = try readValue(rd, type)
        let cur = try readValue(rd, type)
        let form = try rd.u8()
        var vals: [Int64] = []
        if form == 1 {
            _ = try readValue(rd, type); _ = try readValue(rd, type); _ = try readValue(rd, type)
        } else if form == 2 {
            let n = Int(try rd.u16())
            for _ in 0..<n { vals.append(try readValue(rd, type)) }
            if twoLists {
                let n2 = Int(try rd.u16())
                for _ in 0..<n2 { _ = try readValue(rd, type) }
            }
        }
        return Prop(code: code, type: UInt16(type), current: cur, values: vals)
    }

    private func plausibleNext(_ rd: Reader, last: Bool) -> Bool {
        if last { return true }
        let c = rd.peek16()
        return (0x5000...0x5FFF).contains(c) || (0xD000...0xDFFF).contains(c)
    }

    func refreshProps() async throws {
        let r = try await t.transaction(0x9209)
        guard r.ok, !r.data.isEmpty else { log("0x9209 : \(r.hex)"); return }
        let rd = Reader(r.data)
        do {
            let count = try rd.u64()
            var i: UInt64 = 0
            while i < count {
                let start = rd.pos
                let last = i == count - 1
                var rec: Prop? = nil
                if let p = try? parseRecord(rd, twoLists: false), plausibleNext(rd, last: last) { rec = p }
                if rec == nil {
                    rd.pos = start
                    let p = try parseRecord(rd, twoLists: true)
                    if !plausibleNext(rd, last: last) {
                        log("Lecture des propriétés interrompue après \(i) éléments")
                        break
                    }
                    rec = p
                }
                if let p = rec { props[p.code] = p }
                i += 1
            }
        } catch {
            log("Lecture des propriétés : \(error.localizedDescription)")
        }
    }

    func prop(_ code: UInt16) -> Int64? { props[code]?.current }

    // MARK: live view et photos

    func liveView() async throws -> Data? {
        let oi = try await t.transaction(0x1008, [hLive], timeout: 3)
        if !oi.ok { lastLiveCode = oi.code; return nil }
        let r = try await t.transaction(0x1009, [hLive], timeout: 3)
        if !r.ok || r.data.isEmpty { lastLiveCode = r.code; return nil }
        lastLiveCode = 0x2001
        return extractJpeg(r.data)
    }

    private func extractJpeg(_ d: Data) -> Data? {
        let a = [UInt8](d)
        if a.count > 10 {
            let off = Int(le32(d, 0)), size = Int(le32(d, 4))
            if off >= 8, off < a.count - 2, size > 0, off + size <= a.count, a[off] == 0xFF, a[off + 1] == 0xD8 {
                return Data(a[off..<(off + size)])
            }
        }
        guard let s = (0..<(a.count - 1)).first(where: { a[$0] == 0xFF && a[$0 + 1] == 0xD8 }) else { return nil }
        var e = a.count
        if let f = stride(from: a.count - 2, through: s, by: -1).first(where: { a[$0] == 0xFF && a[$0 + 1] == 0xD9 }) { e = f + 2 }
        return Data(a[s..<e])
    }

    /// Photo en mémoire du boîtier ? (ObjectInMemory 0xD215 > 0x8000)
    func shotWaiting() -> Bool { (prop(0xD215) ?? 0) > 0x8000 }

    func fetchShot(into dir: URL) async throws -> URL? {
        let oi = try await t.transaction(0x1008, [hShot])
        guard oi.ok, !oi.data.isEmpty else { log("GetObjectInfo photo : \(oi.hex)"); return nil }
        var name = ""
        var format: UInt16 = 0
        var size: UInt32 = 0
        do {
            let rd = Reader(oi.data)
            try rd.skip(4)
            format = try rd.u16()
            try rd.skip(2)
            size = try rd.u32()
            rd.pos = 52
            name = try rd.string()
        } catch {}
        if name.trimmingCharacters(in: .whitespaces).isEmpty {
            name = "DSC_\(Int(Date().timeIntervalSince1970)).\(format == 0x3801 ? "JPG" : "ARW")"
        }
        log("Réception de \(name) (\(size / 1024) Ko)")
        let r = try await t.transaction(0x1009, [hShot], timeout: 60)
        guard r.ok, !r.data.isEmpty else { log("GetObject photo : \(r.hex)"); return nil }
        var target = dir.appendingPathComponent(name)
        if FileManager.default.fileExists(atPath: target.path) {
            target = dir.appendingPathComponent("\(Int(Date().timeIntervalSince1970))_\(name)")
        }
        try r.data.write(to: target)
        return target
    }
}
