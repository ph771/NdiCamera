// CameraManager.swift - Gerenciador AVFoundation de Câmera para iOS (Modo Pro, Lentes & NDI)
import Foundation
import AVFoundation
import UIKit

class CameraManager: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate {

    @Published var isStreaming: Bool = false
    @Published var isProMode: Bool = false
    @Published var currentIso: Float = 400.0
    @Published var currentShutterSeconds: Double = 1.0 / 60.0
    @Published var currentFocusPosition: Float = 0.5
    @Published var isTorchOn: Bool = false
    @Published var fps: Int = 30
    @Published var is1080p: Bool = true
    @Published var statusText: String = "NDI PARADO"

    let session = AVCaptureSession()
    private var videoDeviceInput: AVCaptureDeviceInput?
    private val videoOutput = AVCaptureVideoDataOutput()
    private val videoQueue = DispatchQueue(label: "com.ndiflash.videoQueue", qos: .userInitiated)

    override init() {
        super.init()
        setupCamera()
    }

    func setupCamera() {
        session.beginConfiguration()
        session.sessionPreset = is1080p ? .hd1920x1080 : .hd1280x720

        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back) else {
            print("[iOS Camera] Erro ao obter câmera traseira.")
            session.commitConfiguration()
            return
        }

        do {
            let input = try AVCaptureDeviceInput(device: device)
            if session.canAddInput(input) {
                session.addInput(input)
                videoDeviceInput = input
            }

            videoOutput.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: Int(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange)]
            videoOutput.alwaysDiscardsLateVideoFrames = true
            videoOutput.setSampleBufferDelegate(self, queue: videoQueue)

            if session.canAddOutput(videoOutput) {
                session.addOutput(videoOutput)
            }
        } catch {
            print("[iOS Camera] Erro de configuração: \(error)")
        }

        session.commitConfiguration()
        DispatchQueue.global(qos: .userInitiated).async {
            self.session.startRunning()
        }
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard isStreaming, let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        NdiBridge.sharedInstance().sendVideoFrame(pixelBuffer, fpsNum: Int32(fps * 1000), fpsDen: 1000, mirror: false)
    }

    func applyProSettings(iso: Float, shutterFraction: Double, focus: Float) {
        guard let device = videoDeviceInput?.device else { return }
        do {
            try device.lockForConfiguration()

            if isProMode {
                let targetDuration = CMTime(value: 1, timescale: Int32(1.0 / shutterFraction))
                device.setExposureModeCustom(duration: targetDuration, iso: iso, completionHandler: nil)
                device.setFocusModeLocked(lensPosition: focus, completionHandler: nil)
            } else {
                device.exposureMode = .continuousAutoExposure
                device.focusMode = .continuousAutoFocus
            }

            device.unlockForConfiguration()
        } catch {
            print("[iOS Pro Mode] Erro ao aplicar configurações: \(error)")
        }
    }

    func toggleTorch() {
        guard let device = videoDeviceInput?.device, device.hasTorch else { return }
        do {
            try device.lockForConfiguration()
            isTorchOn.toggle()
            device.torchMode = isTorchOn ? .on : .off
            device.unlockForConfiguration()
        } catch {}
    }

    func toggleNdiStream() {
        isStreaming.toggle()
        if isStreaming {
            let deviceName = "\(UIDevice.current.name)-NDIFlashiOS"
            _ = NdiBridge.sharedInstance().initSender(withName: deviceName)
            statusText = "LIVE | NDI ATIVO"
        } else {
            NdiBridge.sharedInstance().releaseSender()
            statusText = "NDI PARADO"
        }
    }
}
