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
/// - Keeps iOS hardware at native 48/44.1 kHz (never forcing 8 kHz on VoiceProcessingIO)
/// - Captures iPhone / AirPods microphone -> resamples cleanly to 8 kHz μ-law -> Android
/// - Plays incoming 8 kHz μ-law from Android -> iPhone earpiece / speaker / AirPods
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
        var opts: AVAudioSession.CategoryOptions = [.allowBluetooth, .allowBluetoothA2DP, .mixWithOthers]
        if useIphoneSpeaker {
            opts.insert(.defaultToSpeaker)
        }
        try? session.setCategory(.playAndRecord, mode: .voiceChat, options: opts)
        try? session.setPreferredIOBufferDuration(0.02)
        try? session.setActive(true)
        if useIphoneSpeaker {
            try? session.overrideOutputAudioPort(.speaker)
        }

        // Try with VoiceProcessing first, then fallback without VoiceProcessing
        if !tryBootAudioEngine(enableVoiceProcessing: true) {
            if !tryBootAudioEngine(enableVoiceProcessing: false) {
                try? session.setCategory(.playAndRecord, mode: .default, options: opts)
                try? session.setActive(true)
                _ = tryBootAudioEngine(enableVoiceProcessing: false)
            }
        }
    }

    private func tryBootAudioEngine(enableVoiceProcessing: Bool) -> Bool {
        let audioEngine = AVAudioEngine()
        let input = audioEngine.inputNode

        if enableVoiceProcessing {
            try? input.setVoiceProcessingEnabled(true)
        }

        let player = AVAudioPlayerNode()
        audioEngine.attach(player)
        if let playFmt = playbackFormat {
            audioEngine.connect(player, to: audioEngine.mainMixerNode, format: playFmt)
        }

        lastConverterSourceFormat = nil
        converter = nil

        // Pass format: nil so AVAudioEngine picks the node's exact active format (prevents -50 / zero-frame failures)
        input.installTap(onBus: 0, bufferSize: 1024, format: nil) { [weak self] buffer, _ in
            guard let self = self, self.isRunning, !self.isMicMuted, let outFmt = self.targetMicFormat else { return }
            self.processCapturedTapBuffer(buffer, outFormat: outFmt)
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
        } catch {
            input.removeTap(onBus: 0)
            audioEngine.stop()
            return false
        }
    }

    func setIphoneSpeaker(_ enabled: Bool) {
        let session = AVAudioSession.sharedInstance()
        try? session.overrideOutputAudioPort(enabled ? .speaker : .none)
    }

    func playInboundMuLaw(_ data: Data) {
        guard isRunning, !data.isEmpty, let fmt = playbackFormat, let player = playerNode else { return }

        // Cap queued audio buffers to max 4 (~160ms) so latency never builds up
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
        if rxCount == 1 || rxCount % 20 == 0 {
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

        converter.reset()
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

        // Split into 320-byte (40ms) frames matching Android CallAudioEngine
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

        if txCount % 25 == 0 {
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
}
