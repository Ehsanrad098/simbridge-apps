import Foundation
import AVFoundation
import AudioToolbox

/// Plays an audible iPhone ringtone + vibration whenever Android has an incoming call,
/// ensuring the user always hears ringing even if CallKit is silenced or unavailable.
final class RingtonePlayer {
    static let shared = RingtonePlayer()

    private var player: AVAudioPlayer?
    private var timer: Timer?
    private var isRinging: Bool = false

    func startRinging() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, !self.isRinging else { return }
            self.isRinging = true

            let session = AVAudioSession.sharedInstance()
            try? session.setCategory(.playback, mode: .default, options: [.mixWithOthers])
            try? session.setActive(true)

            if self.player == nil, let wavData = Self.makeRingtoneWavData() {
                self.player = try? AVAudioPlayer(data: wavData)
                self.player?.volume = 1.0
                self.player?.numberOfLoops = -1
                self.player?.prepareToPlay()
            }
            self.player?.currentTime = 0
            self.player?.play()

            AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
            self.timer?.invalidate()
            self.timer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in
                guard let self = self, self.isRinging else { return }
                AudioServicesPlaySystemSound(kSystemSoundID_Vibrate)
                if self.player?.isPlaying != true {
                    self.player?.play()
                }
            }
        }
    }

    func stopRinging() {
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.isRinging = false
            self.timer?.invalidate()
            self.timer = nil
            self.player?.stop()
        }
    }

    /// Generates a crisp 2-second classic dual-tone ringtone WAV in memory (no bundled audio file needed).
    private static func makeRingtoneWavData() -> Data? {
        let sampleRate = 22050
        let durationSec = 2.0
        let totalSamples = Int(Double(sampleRate) * durationSec)
        var pcm = Data(capacity: totalSamples * 2)

        for i in 0..<totalSamples {
            let t = Double(i) / Double(sampleRate)
            // Two short rings (0.0-0.4s and 0.55-0.95s), then 1s silence
            let active = (t < 0.40) || (t >= 0.55 && t < 0.95)
            let sampleVal: Int16
            if active {
                let s1 = sin(2.0 * .pi * 880.0 * t)
                let s2 = sin(2.0 * .pi * 1108.73 * t)
                let amp = 0.35 * (s1 + s2)
                sampleVal = Int16(max(-32767.0, min(32767.0, amp * 32767.0)))
            } else {
                sampleVal = 0
            }
            var le = sampleVal.littleEndian
            withUnsafeBytes(of: &le) { pcm.append(contentsOf: $0) }
        }

        var wav = Data()
        let dataSize = UInt32(pcm.count)
        let chunkSize = UInt32(36 + dataSize)
        wav.append(contentsOf: "RIFF".utf8)
        withUnsafeBytes(of: chunkSize.littleEndian) { wav.append(contentsOf: $0) }
        wav.append(contentsOf: "WAVEfmt ".utf8)
        var fmtLen = UInt32(16).littleEndian
        var audioFmt = UInt16(1).littleEndian
        var channels = UInt16(1).littleEndian
        var sRate = UInt32(sampleRate).littleEndian
        var byteRate = UInt32(sampleRate * 2).littleEndian
        var blockAlign = UInt16(2).littleEndian
        var bitsPerSample = UInt16(16).littleEndian
        withUnsafeBytes(of: &fmtLen) { wav.append(contentsOf: $0) }
        withUnsafeBytes(of: &audioFmt) { wav.append(contentsOf: $0) }
        withUnsafeBytes(of: &channels) { wav.append(contentsOf: $0) }
        withUnsafeBytes(of: &sRate) { wav.append(contentsOf: $0) }
        withUnsafeBytes(of: &byteRate) { wav.append(contentsOf: $0) }
        withUnsafeBytes(of: &blockAlign) { wav.append(contentsOf: $0) }
        withUnsafeBytes(of: &bitsPerSample) { wav.append(contentsOf: $0) }
        wav.append(contentsOf: "data".utf8)
        var dSize = dataSize.littleEndian
        withUnsafeBytes(of: &dSize) { wav.append(contentsOf: $0) }
        wav.append(pcm)
        return wav
    }
}
