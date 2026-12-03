import SwiftUI

@main
struct AOTetherApp: App {
    @StateObject private var model = Model()

    var body: some Scene {
        WindowGroup("AO Tether") {
            ContentView()
                .environmentObject(model)
                .frame(minWidth: 960, minHeight: 560)
                .onAppear { model.start() }
        }
    }
}
