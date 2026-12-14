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
/// - Uses valid AVAudioSession options (.allowBluetooth without invalid .allowBluetoothA2DP in .voiceChat)
/// - Keeps playback working even if mic permission or VoiceProcessing is unavailable
/// - Reports live status diagnostics & RX/TX frame counts
final class VoiceDuplexEngine {
    static let streamSampleRate: Double = 8000.0

    private var engine: AVAudioEngine?
    private var playerNode: AVAudioPlayerNode?
    private var converter: AVAudioConverter?
    private var lastConverterSourceFormat: AVAudioFormat?
    private let audioQueue = DispatchQueue(label: "com.simbridge.client.voice", qos: .userInteractive)

    private let playbackFormat = AVAudioFormat(
        commonFormat: .pcmFormatFloat32,
        sampleRate: streamSampleRate,
        channels: 1,
        interleaved: false
    )
    private let targetMicFormat = AVAudioFormat(
        commonFormat: .pcmFormatInt16,
        sampleRate: streamSampleRate,
        channels: 1,
        interleaved: true
    )

    private(set) var isRunning: Bool = false
    var isMicMuted: Bool = false
    var onOutboundMuLawFrame: ((Data) -> Void)?
    var onStatsChanged: ((Int, Int) -> Void)?
    var onDiagnosticChanged: ((String) -> Void)?

    private var txCount: Int = 0
    private var rxCount: Int = 0
    private var queuedPlaybackCount: Int = 0
    private let bufferCounterLock = NSLock()

    func start(useIphoneSpeaker: Bool = false, forceRestart: Bool = false) {
        audioQueue.async { [weak self] in
            self?.startInternal(useIphoneSpeaker: useIphoneSpeaker, forceRestart: forceRestart)
        }
    }

    private func startInternal(useIphoneSpeaker: Bool, forceRestart: Bool) {
        if isRunning {
            if !forceRestart { return }
            stopInternal()
        }

        RingtonePlayer.shared.stopRinging()

        let session = AVAudioSession.sharedInstance()
        if session.recordPermission == .undetermined {
            session.requestRecordPermission { [weak self] granted in
                if granted {
                    self?.start(useIphoneSpeaker: useIphoneSpeaker, forceRestart: true)
                } else {
                    self?.reportDiag("مجوز میکروفون آیفون تایید نشد")
                }
            }
            return
        }

        // IMPORTANT: .allowBluetoothA2DP is NOT valid with .voiceChat mode and causes OSStatus -50!
        let baseOpts: AVAudioSession.CategoryOptions = useIphoneSpeaker
            ? [.allowBluetooth, .defaultToSpeaker]
            : [.allowBluetooth]

        var sessionOk = false
        do {
            try session.setCategory(.playAndRecord, mode: .voiceChat, options: baseOpts)
            try session.setPreferredIOBufferDuration(0.02)
            try session.setActive(true)
            sessionOk = true
        } catch {
            do {
                try session.setCategory(.playAndRecord, mode: .default, options: baseOpts)
                try session.setActive(true)
                sessionOk = true
            } catch {
                do {
                    try session.setCategory(.playAndRecord, options: [.defaultToSpeaker])
                    try session.setActive(true)
                    sessionOk = true
                } catch let lastErr {
                    reportDiag("خطای سشن صوتی آیفون: \(lastErr.localizedDescription)")
                }
            }
        }

        if sessionOk && useIphoneSpeaker {
            try? session.overrideOutputAudioPort(.speaker)
        }

        // Boot full-duplex (VoiceProcessing -> normal duplex -> playback-only fallback)
        if tryBootAudioEngine(enableVoiceProcessing: true, includeMic: true) {
            reportDiag("صدا فعال (میکروفون + اسپیکر + حذف اکو)")
        } else if tryBootAudioEngine(enableVoiceProcessing: false, includeMic: true) {
            reportDiag("صدا فعال (میکروفون + اسپیکر)")
        } else if tryBootPlaybackOnlyEngine() {
            reportDiag("فقط دریافت صدا فعال شد (خطا در میکروفون آیفون)")
        }
    }

    private func tryBootAudioEngine(enableVoiceProcessing: Bool, includeMic: Bool) -> Bool {
        let audioEngine = AVAudioEngine()
        let input = audioEngine.inputNode

        if enableVoiceProcessing && includeMic {
            try? input.setVoiceProcessingEnabled(true)
        }

        let player = AVAudioPlayerNode()
        audioEngine.attach(player)
        if let playFmt = playbackFormat {
            audioEngine.connect(player, to: audioEngine.mainMixerNode, format: playFmt)
        }

        lastConverterSourceFormat = nil
        converter = nil

        if includeMic {
            input.installTap(onBus: 0, bufferSize: 1024, format: nil) { [weak self] buffer, _ in
                guard let self = self, self.isRunning, !self.isMicMuted, let outFmt = self.targetMicFormat else { return }
                self.processCapturedTapBuffer(buffer, outFormat: outFmt)
            }
        }

        audioEngine.prepare()
        do {
            try audioEngine.start()
            player.play()
            self.engine = audioEngine
            self.playerNode = player
            self.txCount = 0
            self.rxCount = 0
            self.isRunning = true
            return true
        } catch let err {
            if includeMic {
                input.removeTap(onBus: 0)
            }
            audioEngine.stop()
            reportDiag("تلاش صوتی ناموفق (\(err.localizedDescription))")
            return false
        }
    }

    private func tryBootPlaybackOnlyEngine() -> Bool {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, options: [])
        try? session.setActive(true)

        let audioEngine = AVAudioEngine()
        let player = AVAudioPlayerNode()
        audioEngine.attach(player)
        if let playFmt = playbackFormat {
            audioEngine.connect(player, to: audioEngine.mainMixerNode, format: playFmt)
        }
        audioEngine.prepare()
        do {
            try audioEngine.start()
            player.play()
            self.engine = audioEngine
            self.playerNode = player
            self.txCount = 0
            self.rxCount = 0
            self.isRunning = true
            return true
        } catch let err {
            audioEngine.stop()
            reportDiag("خطای کامل موتور صدای آیفون: \(err.localizedDescription)")
            return false
        }
    }

    func setIphoneSpeaker(_ enabled: Bool) {
        let session = AVAudioSession.sharedInstance()
        try? session.overrideOutputAudioPort(enabled ? .speaker : .none)
    }

    func playInboundMuLaw(_ data: Data) {
        guard isRunning, !data.isEmpty, let fmt = playbackFormat, let player = playerNode else { return }

        bufferCounterLock.lock()
        if queuedPlaybackCount >= 4 {
            bufferCounterLock.unlock()
            return
        }
        queuedPlaybackCount += 1
        bufferCounterLock.unlock()

        let floats = MuLawCodec.decodeToFloats(data)
        guard let pcmBuf = AVAudioPCMBuffer(pcmFormat: fmt, frameCapacity: AVAudioFrameCount(floats.count)),
              let ch = pcmBuf.floatChannelData?[0] else {
            bufferCounterLock.lock()
            queuedPlaybackCount = max(0, queuedPlaybackCount - 1)
            bufferCounterLock.unlock()
            return
        }
        pcmBuf.frameLength = AVAudioFrameCount(floats.count)
        for i in 0..<floats.count {
            ch[i] = floats[i]
        }
        if !player.isPlaying {
            player.play()
        }
        player.scheduleBuffer(pcmBuf) { [weak self] in
            guard let self = self else { return }
            self.bufferCounterLock.lock()
            self.queuedPlaybackCount = max(0, self.queuedPlaybackCount - 1)
            self.bufferCounterLock.unlock()
        }

        rxCount += 1
        if rxCount == 1 || rxCount % 15 == 0 {
            let rx = rxCount
            let tx = txCount
            DispatchQueue.main.async { [weak self] in
                self?.onStatsChanged?(rx, tx)
            }
        }
    }

    private func processCapturedTapBuffer(_ buffer: AVAudioPCMBuffer, outFormat: AVAudioFormat) {
        let monoFmt: AVAudioFormat?
        if buffer.format.channelCount > 1 {
            monoFmt = AVAudioFormat(
                commonFormat: .pcmFormatFloat32,
                sampleRate: buffer.format.sampleRate,
                channels: 1,
                interleaved: false
            )
        } else {
            monoFmt = nil
        }

        let monoBuffer = toMonoIfNeeded(buffer, monoFormat: monoFmt)
        if converter == nil || lastConverterSourceFormat != monoBuffer.format {
            converter = AVAudioConverter(from: monoBuffer.format, to: outFormat)
            lastConverterSourceFormat = monoBuffer.format
        }
        guard let conv = converter else { return }
        convertAndSendMicBuffer(monoBuffer, converter: conv, outFormat: outFormat)
    }

    private func toMonoIfNeeded(_ buffer: AVAudioPCMBuffer, monoFormat: AVAudioFormat?) -> AVAudioPCMBuffer {
        if buffer.format.channelCount <= 1 {
            return buffer
        }
        guard let monoFmt = monoFormat,
              let monoBuf = AVAudioPCMBuffer(pcmFormat: monoFmt, frameCapacity: buffer.frameLength),
              let src0 = buffer.floatChannelData?[0],
              let dst = monoBuf.floatChannelData?[0] else {
            return buffer
        }
        let frames = Int(buffer.frameLength)
        monoBuf.frameLength = buffer.frameLength
        for i in 0..<frames {
            dst[i] = src0[i]
        }
        return monoBuf
    }

    private func convertAndSendMicBuffer(
        _ inputBuffer: AVAudioPCMBuffer,
        converter: AVAudioConverter,
        outFormat: AVAudioFormat
    ) {
        let ratio = outFormat.sampleRate / max(1.0, inputBuffer.format.sampleRate)
        let outCapacity = AVAudioFrameCount(Double(inputBuffer.frameLength) * ratio) + 32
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

        let chunkSize = 320
        var idx = 0
        while idx < count {
            let end = min(idx + chunkSize, count)
            var ulaw = Data(capacity: end - idx)
            for i in idx..<end {
                ulaw.append(MuLawCodec.encodeSample(int16Ptr[i]))
            }
            onOutboundMuLawFrame?(ulaw)
            txCount += 1
            idx = end
        }

        if txCount == 1 || txCount % 15 == 0 {
            let rx = rxCount
            let tx = txCount
            DispatchQueue.main.async { [weak self] in
                self?.onStatsChanged?(rx, tx)
            }
        }
    }

    func stop() {
        audioQueue.async { [weak self] in
            self?.stopInternal()
        }
    }

    private func stopInternal() {
        isRunning = false
        engine?.inputNode.removeTap(onBus: 0)
        playerNode?.stop()
        engine?.stop()
        playerNode = nil
        engine = nil
        converter = nil
        txCount = 0
        rxCount = 0
        bufferCounterLock.lock()
        queuedPlaybackCount = 0
        bufferCounterLock.unlock()
        DispatchQueue.main.async { [weak self] in
            self?.onStatsChanged?(0, 0)
        }
    }

    private func reportDiag(_ text: String) {
        DispatchQueue.main.async { [weak self] in
            self?.onDiagnosticChanged?(text)
        }
    }
}
