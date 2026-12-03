import AppKit
import ImageIO
import SwiftUI

private let bg = Color(red: 0x10 / 255, green: 0x0B / 255, blue: 0x08 / 255)
private let card = Color(red: 0x1E / 255, green: 0x17 / 255, blue: 0x13 / 255)
private let accent = Color(red: 0xE4 / 255, green: 0x7F / 255, blue: 0x05 / 255)
private let brown = Color(red: 0x89 / 255, green: 0x33 / 255, blue: 0x00 / 255)
private let teal = Color(red: 0x15 / 255, green: 0xCB / 255, blue: 0x98 / 255)
private let muted = Color(red: 0xA8 / 255, green: 0x9C / 255, blue: 0x93 / 255)

struct ContentView: View {
    @EnvironmentObject var m: Model
    @EnvironmentObject var d: Delivery
    @State private var showDelivery = false
    @State private var confirmDelete = false

    private var dotColor: Color {
        switch m.state {
        case .idle: return muted
        case .working: return accent
        case .ready: return teal
        case .error: return .red
        }
    }

    var body: some View {
        HStack(alignment: .top, spacing: 18) {
            monitor
            queue.frame(width: 340)
        }
        .padding(18)
        .background(bg)
        .preferredColorScheme(.dark)
    }

    private var monitor: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 8) {
                Circle().fill(dotColor).frame(width: 10, height: 10)
                Text(m.title).font(.headline).foregroundColor(.white)
                Spacer()
                Button("Réessayer") { m.retry() }.buttonStyle(.link).foregroundColor(teal)
                Button("Copier le journal") { m.copyLog() }.buttonStyle(.link).foregroundColor(teal)
            }
            if !m.detail.isEmpty { Text(m.detail).font(.caption).foregroundColor(muted) }
            ZStack {
                RoundedRectangle(cornerRadius: 16).fill(Color.black)
                if let img = m.frame {
                    Image(nsImage: img).resizable().scaledToFit().clipShape(RoundedRectangle(cornerRadius: 16))
                } else {
                    Text("Le moniteur apparaîtra ici").foregroundColor(muted)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            Text(m.infoMain).font(.title2.bold()).foregroundColor(.white).frame(maxWidth: .infinity)
            Text(m.infoSub).font(.caption).foregroundColor(muted).frame(maxWidth: .infinity)
            DisclosureGroup("Journal technique") {
                ScrollView {
                    Text(m.logText).font(.system(size: 10, design: .monospaced)).foregroundColor(muted)
                        .frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled)
                }.frame(height: 110)
            }.foregroundColor(muted)
        }
    }

    private var queue: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("En attente d'import (\(m.pending.count))").font(.title3.bold()).foregroundColor(.white)
            HStack {
                Text(d.statusText).font(.caption).foregroundColor(teal)
                Spacer()
                Button("Livraison client : réglages") { showDelivery = true }.buttonStyle(.link).foregroundColor(teal)
            }
            .sheet(isPresented: $showDelivery) { DeliverySheet().environmentObject(d) }
            ScrollView {
                VStack(spacing: 8) {
                    if m.pending.isEmpty {
                        Text("Les photos prises avec le boîtier apparaîtront ici.")
                            .foregroundColor(muted).multilineTextAlignment(.center)
                            .frame(maxWidth: .infinity).padding(24)
                            .background(RoundedRectangle(cornerRadius: 14).fill(card))
                    }
                    ForEach(m.pending) { f in row(f) }
                }
            }
            .frame(maxHeight: .infinity)
            actionButton(m.selected.count == m.pending.count && !m.pending.isEmpty ? "Tout désélectionner" : "Tout sélectionner", filled: false) {
                m.toggleSelectAll()
            }.disabled(m.pending.isEmpty)
            actionButton("Envoyer au client (\(m.selected.count))", filled: false) {
                m.pending.filter { m.selected.contains($0.id) }.forEach { d.enqueue($0.url) }
            }.disabled(m.selected.isEmpty || d.config.mode == "off")
            actionButton("Importer la sélection (\(m.selected.count))", filled: true) { m.importSelected() }
                .disabled(m.selected.isEmpty)
            actionButton("Tout importer", filled: false) { m.importAll() }.disabled(m.pending.isEmpty)
            HStack {
                if !m.selected.isEmpty {
                    Button("Supprimer la sélection") { confirmDelete = true }.buttonStyle(.link).foregroundColor(muted)
                }
                Spacer()
                Button("Ouvrir le dossier des imports") { m.openImportFolder() }.buttonStyle(.link).foregroundColor(teal)
            }
            .confirmationDialog("Supprimer \(m.selected.count) photo(s) ?", isPresented: $confirmDelete) {
                Button("Supprimer", role: .destructive) { m.deleteSelected() }
            }
            DisclosureGroup("Historique des imports") {
                ScrollView {
                    Text(m.history.isEmpty ? "Aucun import pour l'instant." : m.history.prefix(12).joined(separator: "\n"))
                        .font(.caption).foregroundColor(muted).frame(maxWidth: .infinity, alignment: .leading)
                }.frame(height: 90)
            }.foregroundColor(muted)
        }
    }

    private func row(_ f: PendingFile) -> some View {
        HStack(spacing: 10) {
            Toggle("", isOn: Binding(
                get: { m.selected.contains(f.id) },
                set: { on in if on { m.selected.insert(f.id) } else { m.selected.remove(f.id) } }
            )).labelsHidden().toggleStyle(.checkbox)
            Thumb(url: f.url).frame(width: 56, height: 56)
            VStack(alignment: .leading, spacing: 2) {
                Text(f.name).font(.subheadline.bold()).foregroundColor(.white)
                Text(ByteCountFormatter.string(fromByteCount: f.size, countStyle: .file)).font(.caption).foregroundColor(muted)
            }
            Spacer()
        }
        .padding(10)
        .background(RoundedRectangle(cornerRadius: 14).fill(card))
        .contentShape(Rectangle())
        .onTapGesture { if m.selected.contains(f.id) { m.selected.remove(f.id) } else { m.selected.insert(f.id) } }
    }

    private func actionButton(_ text: String, filled: Bool, _ action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(text).font(.headline).foregroundColor(.white)
                .frame(maxWidth: .infinity).frame(height: 40)
                .background(
                    Group {
                        if filled {
                            RoundedRectangle(cornerRadius: 14).fill(LinearGradient(colors: [accent, brown, teal], startPoint: .bottomLeading, endPoint: .topTrailing))
                        } else {
                            RoundedRectangle(cornerRadius: 14).stroke(accent, lineWidth: 2)
                        }
                    }
                )
        }.buttonStyle(.plain)
    }
}

/// Miniature d'une photo (JPEG ou RAW : macOS sait lire l'aperçu des ARW).
struct Thumb: View {
    let url: URL
    @State private var img: NSImage?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 10).fill(brown)
            if let img = img {
                Image(nsImage: img).resizable().scaledToFill().clipShape(RoundedRectangle(cornerRadius: 10))
            } else {
                Text(url.pathExtension.uppercased()).font(.caption.bold()).foregroundColor(.white)
            }
        }
        .onAppear {
            DispatchQueue.global(qos: .utility).async {
                guard let src = CGImageSourceCreateWithURL(url as CFURL, nil) else { return }
                let opts: [CFString: Any] = [
                    kCGImageSourceCreateThumbnailFromImageIfAbsent: true,
                    kCGImageSourceThumbnailMaxPixelSize: 200,
                    kCGImageSourceCreateThumbnailWithTransform: true,
                ]
                guard let cg = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return }
                let ns = NSImage(cgImage: cg, size: .zero)
                DispatchQueue.main.async { img = ns }
            }
        }
    }
}
