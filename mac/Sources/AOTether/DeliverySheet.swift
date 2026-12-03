import AppKit
import SwiftUI

/// Réglages « Livraison client » (FTP / FTPS / SFTP ou dossier cloud synchronisé).
struct DeliverySheet: View {
    @EnvironmentObject var d: Delivery
    @Environment(\.dismiss) private var dismiss
    @State private var cfg = DeliveryConfig()
    @State private var password = ""
    @State private var result: String?
    @State private var testing = false

    private let modes: [(String, String)] = [
        ("off", "Désactivé"),
        ("sftp", "SFTP (sécurisé, recommandé)"),
        ("ftps", "FTPS (FTP sécurisé)"),
        ("ftp", "FTP simple"),
        ("folder", "Dossier cloud synchronisé (Drive, MEGA, Dropbox…)"),
    ]

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Livraison client").font(.title2.bold())
            Text("Chaque photo reçue est convertie en JPEG et envoyée au client. Tes originaux restent chez toi.")
                .font(.caption).foregroundColor(.secondary)
            Picker("Mode d'envoi", selection: $cfg.mode) {
                ForEach(modes, id: \.0) { Text($0.1).tag($0.0) }
            }
            if ["sftp", "ftps", "ftp"].contains(cfg.mode) {
                TextField("Adresse du serveur (ex. ftp.monclient.com)", text: $cfg.host)
                TextField("Port (0 = par défaut)", value: $cfg.port, format: .number)
                TextField("Identifiant", text: $cfg.user)
                SecureField("Mot de passe", text: $password)
                TextField("Dossier distant (ex. /photos/evenement)", text: $cfg.dir)
            }
            if cfg.mode == "folder" {
                HStack {
                    Text(cfg.folderPath.isEmpty ? "Aucun dossier choisi" : cfg.folderPath)
                        .font(.caption).foregroundColor(.secondary).lineLimit(2)
                    Spacer()
                    Button("Choisir le dossier…") { chooseFolder() }
                }
                Text("Choisis un dossier de ton Google Drive, MEGA ou Dropbox (l'appli de bureau doit être installée). Partage ensuite ce dossier au client.")
                    .font(.caption).foregroundColor(.secondary)
            }
            TextField("Nom du client (sous-dossier, ex. Mariage-Ali)", text: $cfg.client)
            HStack {
                Stepper("Taille max : \(cfg.maxPx) px", value: $cfg.maxPx, in: 800...6000, step: 200)
                Stepper("Qualité : \(cfg.quality)", value: $cfg.quality, in: 50...100, step: 5)
            }
            Toggle("Envoi automatique à chaque photo reçue", isOn: $cfg.auto)
            Text("Sans envoi automatique, tu coches les photos dans la liste d'attente puis « Envoyer au client ».")
                .font(.caption).foregroundColor(.secondary)
            if let r = result { Text(r).font(.callout).foregroundColor(r.hasPrefix("Connexion réussie") ? .green : .red) }
            HStack {
                Button(testing ? "Test en cours…" : "Tester la connexion") {
                    testing = true; result = nil
                    d.test(cfg, password: password) { err in
                        testing = false
                        result = err == nil ? "Connexion réussie : un fichier ao-tether-test.txt a été envoyé." : "Échec : \(err!)"
                    }
                }.disabled(testing || cfg.mode == "off")
                Spacer()
                Button("Annuler") { dismiss() }
                Button("Enregistrer") { d.save(cfg, password: password); dismiss() }.keyboardShortcut(.defaultAction)
            }
        }
        .padding(20)
        .frame(width: 520)
        .onAppear { cfg = d.config; password = Keychain.get() }
    }

    private func chooseFolder() {
        let p = NSOpenPanel()
        p.canChooseDirectories = true
        p.canChooseFiles = false
        p.canCreateDirectories = true
        p.prompt = "Choisir"
        if p.runModal() == .OK, let u = p.url { cfg.folderPath = u.path }
    }
}
