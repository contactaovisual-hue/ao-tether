import SwiftUI

@main
struct AOTetherApp: App {
    @StateObject private var model = Model()
    @StateObject private var delivery = Delivery()

    var body: some Scene {
        WindowGroup("AO Tether") {
            ContentView()
                .environmentObject(model)
                .environmentObject(delivery)
                .frame(minWidth: 960, minHeight: 560)
                .onAppear {
                    model.delivery = delivery
                    delivery.logger = { model.log($0) }
                    model.start()
                }
        }
    }
}
