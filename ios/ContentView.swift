// ContentView.swift - Interface SwiftUI Blackmagic Broadcast HUD para iPhone
import SwiftUI
import AVFoundation

struct ContentView: View {
    @StateObject private var cameraManager = CameraManager()
    @State private var isCleanFeed: Bool = false

    var body: some View {
        ZStack {
            // Preview da Câmera
            CameraPreviewView(session: cameraManager.session)
                .edgesIgnoringSafeArea(.all)

            if !isCleanFeed {
                // TOP BAR (Blackmagic HUD Superior)
                VStack {
                    HStack {
                        VStack(alignment: .leading, spacing: 4) {
                            HStack {
                                Text("LIVE")
                                    .font(.system(.caption, design: .monospaced))
                                    .fontWeight(.bold)
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(cameraManager.isStreaming ? Color.red : Color.gray)
                                    .cornerRadius(6)
                                    .foregroundColor(.white)

                                Text("ZOOM 1.0x")
                                    .font(.system(.caption, design: .monospaced))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 4)
                                    .background(Color.black.opacity(0.6))
                                    .cornerRadius(6)
                                    .foregroundColor(.yellow)

                                Button(action: { isCleanFeed = true }) {
                                    Text("Clean Feed")
                                        .font(.system(size: 10, weight: .regular))
                                        .padding(.horizontal, 8)
                                        .padding(.vertical, 4)
                                        .background(Color.black.opacity(0.6))
                                        .cornerRadius(6)
                                        .foregroundColor(.white)
                                }
                            }

                            Text(cameraManager.statusText)
                                .font(.system(.caption, design: .monospaced))
                                .padding(.horizontal, 8)
                                .padding(.vertical, 4)
                                .background(Color.black.opacity(0.6))
                                .cornerRadius(6)
                                .foregroundColor(.white)
                        }
                        Spacer()
                    }
                    .padding()

                    Spacer()

                    // PAINEL PRO SLIDERS
                    if cameraManager.isProMode {
                        VStack(spacing: 12) {
                            HStack {
                                Text("ISO: \(Int(cameraManager.currentIso))")
                                    .font(.system(.caption, design: .monospaced))
                                    .foregroundColor(.yellow)
                                    .frame(width: 80, alignment: .leading)
                                Slider(value: $cameraManager.currentIso, in: 100...3200, step: 100) { _ in
                                    cameraManager.applyProSettings(
                                        iso: cameraManager.currentIso,
                                        shutterFraction: cameraManager.currentShutterSeconds,
                                        focus: cameraManager.currentFocusPosition
                                    )
                                }
                            }

                            HStack {
                                Text("FOCO: \(String(format: "%.1f", cameraManager.currentFocusPosition))")
                                    .font(.system(.caption, design: .monospaced))
                                    .foregroundColor(.yellow)
                                    .frame(width: 80, alignment: .leading)
                                Slider(value: $cameraManager.currentFocusPosition, in: 0.0...1.0, step: 0.05) { _ in
                                    cameraManager.applyProSettings(
                                        iso: cameraManager.currentIso,
                                        shutterFraction: cameraManager.currentShutterSeconds,
                                        focus: cameraManager.currentFocusPosition
                                    )
                                }
                            }
                        }
                        .padding()
                        .background(Color.black.opacity(0.75))
                        .cornerRadius(12)
                        .padding(.horizontal)
                    }

                    // BARRA INFERIOR DE CONTROLES
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            Button(action: {
                                cameraManager.isProMode.toggle()
                            }) {
                                Text(cameraManager.isProMode ? "Pro: MANUAL" : "Pro: AUTO")
                                    .font(.system(size: 12, weight: .bold))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(cameraManager.isProMode ? Color.green : Color.black.opacity(0.6))
                                    .cornerRadius(8)
                                    .foregroundColor(.white)
                            }

                            Button(action: { cameraManager.toggleTorch() }) {
                                Text(cameraManager.isTorchOn ? "LUZ: ON" : "LUZ: OFF")
                                    .font(.system(size: 12, weight: .bold))
                                    .padding(.horizontal, 12)
                                    .padding(.vertical, 8)
                                    .background(cameraManager.isTorchOn ? Color.orange : Color.black.opacity(0.6))
                                    .cornerRadius(8)
                                    .foregroundColor(.white)
                            }

                            Button(action: { cameraManager.toggleNdiStream() }) {
                                Text(cameraManager.isStreaming ? "■ PARAR NDI" : "● INICIAR NDI")
                                    .font(.system(size: 12, weight: .bold))
                                    .padding(.horizontal, 16)
                                    .padding(.vertical, 8)
                                    .background(cameraManager.isStreaming ? Color.green : Color.red)
                                    .cornerRadius(8)
                                    .foregroundColor(.white)
                            }
                        }
                        .padding(.horizontal)
                    }
                    .padding(.bottom, 12)
                }
            } else {
                // Clean Feed Restore Button
                VStack {
                    Button(action: { isCleanFeed = false }) {
                        Text("Exibir HUD")
                            .font(.system(size: 12, weight: .bold))
                            .padding(.horizontal, 16)
                            .padding(.vertical, 8)
                            .background(Color.black.opacity(0.6))
                            .cornerRadius(8)
                            .foregroundColor(.white)
                    }
                    .padding(.top, 40)
                    Spacer()
                }
            }
        }
    }
}

struct CameraPreviewView: UIViewRepresentable {
    let session: AVCaptureSession

    func makeUIView(context: Context) -> UIView {
        let view = UIView(frame: UIScreen.main.bounds)
        let previewLayer = AVCaptureVideoPreviewLayer(session: session)
        previewLayer.frame = view.bounds
        previewLayer.videoGravity = .resizeAspectFill
        view.layer.addSublayer(previewLayer)
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {}
}
