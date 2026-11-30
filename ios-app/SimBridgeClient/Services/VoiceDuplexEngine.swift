import Foundation
import AVFoundation

/// ITU-T G.711 μ-law (8000 Hz) codec matching Android Host MuLawCodec
enum MuLawCodec {
    private static let bias: Int = 0x84
    private static let clip: Int = 32635

    private static let decodeTable: [Float] = (0..<256).map { idx in
        let u = (~idx) & 0xFF
        let sign = u & 0x80
        let exponent = (u >> 4) & 0x07
        let mantissa = u & 0x0F
        var sample = ((mantissa << 3) + bias) << exponent
        sample -= bias
        let signedSample = (sign != 0) ? -sample : sample
        return Float(signedSample) / 32768.0
    }

    static func encodeSample(_ pcm: Int16) -> UInt8 {
        var sample = Int(pcm)
        let sign: Int
        if sample < 0 {
            sample = -sample
            sign = 0x80
        } else {
            sign = 0x00
        }
        sample = min(sample, clip) + bias

        var exponent = 7
        var expMask = 0x4000
        while exponent > 0 && (sample & expMask) == 0 {
            exponent -= 1
            expMask >>= 1
        }
        let mantissa = (sample >> (exponent + 3)) & 0x0F
        let ulaw = (~(sign | (exponent << 4) | mantissa)) & 0xFF
        return UInt8(ulaw)
    }

    static func decodeToFloats(_ data: Data) -> [Float] {
        data.map { decodeTable[Int($0)] }
    }
}

/// Full-duplex voice engine on iPhone:
/// - Captures iPhone / AirPods microphone with hardware Voice-Processing AEC -> 8 kHz μ-law -> Android
/// - Plays incoming 8 kHz μ-law from Android -> iPhone earpiece / speaker / AirPods
final class VoiceDuplexEngine {
    static let sampleRate: Double = 8000.0

    private var engine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var converter: AVAudioConverter?
    private let playbackFormat = AVAudioFormat(
        commonFormat: .pcmFormatFloat32,
        sampleRate: sampleRate,
        channels: 1,
        interleaved: false
    )
    private let targetMicFormat = AVAudioFormat(
        commonFormat: .pcmFormatInt16,
        sampleRate: sampleRate,
        channels: 1,
        interleaved: true
    )

    private(set) var isRunning: Bool = false
    var isMicMuted: Bool = false
    var onOutboundMuLawFrame: ((Data) -> Void)?

    func start(useIphoneSpeaker: Bool = false) {
        if isRunning { return }

        let session = AVAudioSession.sharedInstance()
        var opts: AVAudioSession.CategoryOptions = [.allowBluetooth, .allowBluetoothA2DP]
        if useIphoneSpeaker {
            opts.insert(.defaultToSpeaker)
        }
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: opts)
        try? session.setPreferredSampleRate(Self.sampleRate)
        try? session.setPreferredIOBufferDuration(0.02)
        try? session.setActive(true)

        let audioEngine = AVAudioEngine()
        let input = audioEngine.inputNode
        // Enable iOS hardware Voice Processing Acoustic Echo Cancellation (AEC)
        try? input.setVoiceProcessingEnabled(true)

        let player = AVAudioPlayerNode()
        audioEngine.attach(player)
        if let playFmt = playbackFormat {
            audioEngine.connect(player, to: audioEngine.mainMixerNode, format: playFmt)
        }

        let hwFormat = input.inputFormat(forBus: 0)
        if hwFormat.sampleRate > 0, let outFmt = targetMicFormat {
            let conv = AVAudioConverter(from: hwFormat, to: outFmt)
            self.converter = conv

            input.installTap(onBus: 0, bufferSize: 1024, format: hwFormat) { [weak self] buffer, _ in
                guard let self = self, self.isRunning, !self.isMicMuted, let conv = self.converter else { return }
                self.convertAndSendMicBuffer(buffer, converter: conv, outFormat: outFmt)
            }
        }

        do {
            try audioEngine.start()
            player.play()
            self.engine = audioEngine
            self.playerNode = player
            self.isRunning = true
        } catch {
            stop()
        }
    }

    func setIphoneSpeaker(_ enabled: Bool) {
        let session = AVAudioSession.sharedInstance()
        try? session.overrideOutputAudioPort(enabled ? .speaker : .none)
    }

    func playInboundMuLaw(_ data: Data) {
        guard isRunning, !data.isEmpty, let fmt = playbackFormat, let player = playerNode else { return }
        let floats = MuLawCodec.decodeToFloats(data)
        guard let pcmBuf = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(floats.count)),
              let ch = pcmBuf.floatChannelData?[0] else {
            return
        }
        pcmBuf.frameLength = AVAudioFrameCount(floats.count)
        for i in 0..<floats.count {
            ch[i] = floats[i]
        }
        player.scheduleBuffer(pcmBuf, completionHandler: nil)
    }

    private func convertAndSendMicBuffer(
        _ inputBuffer: AVAudioPCMBuffer,
        converter: AVAudioConverter,
        outFormat: AVAudioFormat
    ) {
        let ratio = outFormat.sampleRate / inputBuffer.format.sampleRate
        let outCapacity = AVAudioFrameCount(Double(inputBuffer.frameLength) * ratio) + 16
        guard let outBuffer = AVAudioPCMBuffer(pcmFormat: outFormat, frameCapacity: outCapacity) else { return }

        var consumed = false
        var convError: NSError?
        converter.convert(to: outBuffer, error: &convError) { _, outStatus in
            if consumed {
                outStatus.pointee = .noDataNow
                return nil
            }
            consumed = true
            outStatus.pointee = .haveData
            return inputBuffer
        }

        let count = Int(outBuffer.frameLength)
        guard convError == nil, count > 0, let int16Ptr = outBuffer.int16ChannelData?[0] else { return }

        var ulaw = Data(capacity: count)
        for i in 0..<count {
            ulaw.append(MuLawCodec.encodeSample(int16Ptr[i]))
        }
        onOutboundMuLawFrame?(ulaw)
    }

    func stop() {
        isRunning = false
        engine?.inputNode.removeTap(onBus: 0)
        playerNode?.stop()
        engine?.stop()
        playerNode = nil
        engine = nil
        converter = nil
    }
}
