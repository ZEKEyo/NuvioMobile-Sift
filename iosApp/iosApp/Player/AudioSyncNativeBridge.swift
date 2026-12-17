import ComposeApp
import CoreGraphics
import CryptoKit
import Foundation
import Libavcodec
import Libavformat
import Libavutil
import Libswresample
import Network
import SherpaOnnxC
import UIKit
#if canImport(FoundationModels)
import FoundationModels
#endif

private let audioSyncSampleRate: Int32 = 16_000
private let audioSyncNoTimestamp = Int64.min
private let audioSyncMaxEarlySeekMs: Int64 = 180_000
private let audioSyncMaxLateSeekMs: Int64 = 60_000
private let audioSyncMaxSkipBytes: Int64 = 96_000_000
private let audioSyncMinSpeedRatio = 3.0

enum AudioSyncNativeRegistration {
    static func register() {
        AudioSyncNativeRegistry.shared.register(bridge: AudioSyncNativeBridgeImpl())
    }
}

final class AudioSyncNativeBridgeImpl: NSObject, AudioSyncNativeBridge {
    private let monitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "NuvioAudioSyncNetwork")
    private let pathLock = NSLock()
    private var unmetered = false
    private let proofreadGate = ProofreadGate()

    override init() {
        super.init()
        monitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            self.pathLock.lock()
            self.unmetered = path.status == .satisfied && !path.isExpensive && !path.isConstrained
            self.pathLock.unlock()
        }
        monitor.start(queue: monitorQueue)
    }

    func isNetworkUnmetered() -> Bool {
        pathLock.lock()
        defer { pathLock.unlock() }
        return unmetered
    }

    func readSpots(
        url: String,
        headers: [String: String],
        spotsMs: [KotlinLong],
        spotMs: Int64,
        targetBytes: Int64,
        maxBytes: Int64,
        minSpotMs: Int64,
        audioLanguage: String?,
        sink: any AudioSyncNativePcmSink
    ) -> AudioSyncNativeSpotResult {
        AudioSyncSpotDecoder(url: url, headers: headers, audioLanguage: audioLanguage).read(
            spotsMs: spotsMs.map { $0.int64Value },
            spotMs: spotMs,
            targetBytes: targetBytes,
            maxBytes: maxBytes,
            minSpotMs: minSpotMs,
            sink: sink
        )
    }

    func createRecognizer(
        encoder: String,
        decoder: String,
        joiner: String,
        tokens: String,
        threads: Int32,
        provider: String,
        modelType: String
    ) -> (any AudioSyncNativeRecognizer)? {
        AudioSyncSherpaRecognizer(
            encoder: encoder,
            decoder: decoder,
            joiner: joiner,
            tokens: tokens,
            threads: threads,
            provider: provider,
            modelType: modelType
        )
    }

    func downloadFile(
        url: String,
        destinationPath: String,
        expectedSize: Int64,
        sha256: String,
        progress: any AudioSyncNativeDownloadProgress
    ) -> String? {
        AudioSyncModelDownload(
            url: url,
            destinationPath: destinationPath,
            expectedSize: expectedSize,
            sha256: sha256,
            progress: progress
        ).run()
    }

    func aiProofreaderStatus() -> String {
        #if canImport(FoundationModels)
        if #available(iOS 26.0, *) {
            let model = SystemLanguageModel(
                useCase: .general,
                guardrails: .permissiveContentTransformations
            )
            switch model.availability {
            case .available:
                return "available"
            case .unavailable(let reason):
                switch reason {
                case .deviceNotEligible:
                    return "device_not_eligible"
                case .appleIntelligenceNotEnabled:
                    return "apple_intelligence_disabled"
                case .modelNotReady:
                    return "model_not_ready"
                @unknown default:
                    return "unavailable"
                }
            }
        }
        #endif
        return "requires_ios26"
    }

    func proofreadDubtitle(instructions: String, prompt: String) -> String? {
        #if canImport(FoundationModels)
        if #available(iOS 26.0, *) {
            let model = SystemLanguageModel(
                useCase: .general,
                guardrails: .permissiveContentTransformations
            )
            guard case .available = model.availability else { return nil }
            guard proofreadGate.tryBegin() else { return nil }
            let gate = proofreadGate
            let box = ProofreadResultBox()
            let semaphore = DispatchSemaphore(value: 0)
            let task = Task.detached(priority: .utility) {
                defer {
                    gate.end()
                    semaphore.signal()
                }
                do {
                    try Task.checkCancellation()
                    let session = LanguageModelSession(model: model, instructions: instructions)
                    let options = GenerationOptions(temperature: 0.1, maximumResponseTokens: 140)
                    let response = try await session.respond(to: prompt, options: options)
                    if !Task.isCancelled {
                        box.set(response.content)
                    }
                } catch {
                    // Guardrail violation, cancellation, or busy model -> keep clean Parakeet line.
                    box.set(nil)
                }
            }
            if semaphore.wait(timeout: .now() + .milliseconds(4_500)) == .timedOut {
                task.cancel()
                return nil
            }
            return box.get()
        }
        #endif
        return nil
    }

    func scanVisualSceneAhead(
        url: String,
        headers: [String: String],
        startMs: Int64,
        endMs: Int64
    ) -> AudioSyncNativeVisualDetection? {
        guard ProcessInfo.processInfo.thermalState != .serious,
              ProcessInfo.processInfo.thermalState != .critical else {
            return nil
        }
        return SiftVisualSceneScanner(url: url, headers: headers).scan(startMs: startMs, endMs: endMs)
    }

    func grabSeekThumbnail(
        url: String,
        headers: [String: String],
        positionMs: Int64
    ) -> Data? {
        guard ProcessInfo.processInfo.thermalState != .critical else { return nil }
        return SiftSeekThumbnailGrabber.grab(url: url, headers: headers, positionMs: positionMs)
    }
}

private final class ProofreadGate: @unchecked Sendable {
    private let lock = NSLock()
    private var inFlight = false

    func tryBegin() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if inFlight { return false }
        inFlight = true
        return true
    }

    func end() {
        lock.lock()
        inFlight = false
        lock.unlock()
    }
}

private final class ProofreadResultBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: String?

    func set(_ newValue: String?) {
        lock.lock()
        value = newValue
        lock.unlock()
    }

    func get() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}

private final class AudioSyncSpotDecoder {
    private let url: String
    private let headers: [String: String]
    private let audioLanguage: String?
    private let microseconds = AVRational(num: 1, den: 1_000_000)

    init(url: String, headers: [String: String], audioLanguage: String?) {
        self.url = url
        self.headers = headers
        self.audioLanguage = audioLanguage
    }

    func read(
        spotsMs: [Int64],
        spotMs: Int64,
        targetBytes: Int64,
        maxBytes: Int64,
        minSpotMs: Int64,
        sink: any AudioSyncNativePcmSink
    ) -> AudioSyncNativeSpotResult {
        var formatContext: UnsafeMutablePointer<AVFormatContext>?
        var options: OpaquePointer?
        let userAgent = headers.first { $0.key.caseInsensitiveCompare("User-Agent") == .orderedSame }?.value
        let headerText = headers
            .filter { $0.key.caseInsensitiveCompare("User-Agent") != .orderedSame }
            .map { "\($0.key): \($0.value)\r\n" }
            .joined()
        if !headerText.isEmpty { av_dict_set(&options, "headers", headerText, 0) }
        if let userAgent { av_dict_set(&options, "user_agent", userAgent, 0) }
        av_dict_set(&options, "rw_timeout", "20000000", 0)
        if url.lowercased().hasPrefix("http://") || url.lowercased().hasPrefix("https://") {
            av_dict_set(&options, "reconnect", "1", 0)
            av_dict_set(&options, "reconnect_streamed", "1", 0)
            av_dict_set(&options, "reconnect_delay_max", "3", 0)
        }
        let opened = avformat_open_input(&formatContext, url, nil, &options)
        av_dict_free(&options)
        guard opened >= 0, let context = formatContext else {
            return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "stream could not be opened (ret=\(opened))")
        }
        defer { avformat_close_input(&formatContext) }
        guard avformat_find_stream_info(context, nil) >= 0 else {
            return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "stream info unavailable")
        }
        guard let streamIndex = chooseAudioStream(context),
              let stream = context.pointee.streams[streamIndex],
              let parameters = stream.pointee.codecpar,
              let codec = avcodec_find_decoder(parameters.pointee.codec_id) else {
            return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "no audio track")
        }
        let embeddedTextSubs = collectEnglishTextSubtitleStreams(context)
        setNonAudioDiscard(
            context,
            audioStreamIndex: streamIndex,
            keepSubtitleStreams: Set(embeddedTextSubs.keys),
            discard: AVDISCARD_ALL
        )
        var codecContext = avcodec_alloc_context3(codec)
        defer { avcodec_free_context(&codecContext) }
        guard let decoder = codecContext,
              avcodec_parameters_to_context(decoder, parameters) >= 0,
              avcodec_open2(decoder, codec, nil) >= 0 else {
            return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "audio decoder unavailable")
        }
        var packetStorage = av_packet_alloc()
        var frameStorage = av_frame_alloc()
        defer {
            av_packet_free(&packetStorage)
            av_frame_free(&frameStorage)
        }
        guard let packet = packetStorage, let frame = frameStorage else {
            return AudioSyncNativeSpotResult(sampled: 0, bytes: 0, failure: "out of memory")
        }
        let timeBase = stream.pointee.time_base
        let startTimeUs: Int64 = context.pointee.start_time != audioSyncNoTimestamp
            ? context.pointee.start_time
            : 0
        let startedAt = Date()
        var sampled: Int32 = 0
        var failure: String?
        let pbSeekable = context.pointee.pb?.pointee.seekable ?? 0
        for (index, spotStartMs) in spotsMs.enumerated() {
            if sink.isCancelled() || bytesRead(context) >= maxBytes { break }
            let seekTargetUs = spotStartMs * 1_000 + startTimeUs
            let seekRet = seekToSpot(
                context: context,
                streamIndex: streamIndex,
                keepSubtitleStreams: Set(embeddedTextSubs.keys),
                timeBase: timeBase,
                seekTargetUs: seekTargetUs
            )
            if seekRet < 0 && spotStartMs > 10_000 {
                failure = "stream cannot seek (ret=\(seekRet), at=\(spotStartMs)ms, stream=\(streamIndex), seekable=\(pbSeekable))"
                if pbSeekable == 0 { break }
                continue
            }
            avcodec_flush_buffers(decoder)
            let resampler = AudioSyncResampler()
            let preSkipBytes = bytesRead(context)
            var spotStartBytes = preSkipBytes
            let share = max(0, targetBytes - spotStartBytes) / Int64(spotsMs.count - index)
            let wantStartUs = max(0, (spotStartMs - 1_500) * 1_000)
            let endUs = (spotStartMs + spotMs) * 1_000
            var firstUs: Int64?
            var seekMissReason: String?
            var lastReadErr: Int32 = 0
            var audioPacketsSeen: Int32 = 0
            while !sink.isCancelled() {
                let readRet = av_read_frame(context, packet)
                if readRet < 0 {
                    lastReadErr = readRet
                    break
                }
                defer { av_packet_unref(packet) }
                let pktStreamIdx = Int(packet.pointee.stream_index)
                if let subInfo = embeddedTextSubs[pktStreamIdx] {
                    captureEmbeddedSubtitlePacket(
                        packet: packet,
                        stream: context.pointee.streams[pktStreamIdx],
                        info: subInfo,
                        startTimeUs: startTimeUs
                    )
                    continue
                }
                guard pktStreamIdx == streamIndex else { continue }
                audioPacketsSeen += 1
                let rawTime = packet.pointee.pts != audioSyncNoTimestamp ? packet.pointee.pts : packet.pointee.dts
                guard rawTime != audioSyncNoTimestamp else { continue }
                let timeUs = av_rescale_q(rawTime, timeBase, microseconds) - startTimeUs
                let timeMs = timeUs / 1_000
                if firstUs == nil {
                    if timeMs > spotStartMs + audioSyncMaxLateSeekMs {
                        seekMissReason = "seek overshot (\(timeMs)ms > \(spotStartMs)ms)"
                        break
                    }
                    if spotStartMs - timeMs > audioSyncMaxEarlySeekMs {
                        seekMissReason = "seek landed too early (\(timeMs)ms for \(spotStartMs)ms)"
                        break
                    }
                    if timeUs < wantStartUs {
                        if bytesRead(context) - preSkipBytes >= audioSyncMaxSkipBytes {
                            seekMissReason = "skip cap reached at \(timeMs)ms for \(spotStartMs)ms"
                            break
                        }
                        continue
                    }
                    firstUs = timeUs
                    spotStartBytes = bytesRead(context)
                }
                if timeUs >= endUs { break }
                let readBytes = bytesRead(context)
                if readBytes >= maxBytes { break }
                let spotBytes = readBytes - spotStartBytes
                if spotBytes >= share && !wantsMore(
                    spotBytes: spotBytes,
                    readUs: timeUs - (firstUs ?? timeUs),
                    minSpotMs: minSpotMs,
                    downloadedBytes: readBytes,
                    startedAt: startedAt
                ) {
                    break
                }
                decode(
                    packet: packet,
                    decoder: decoder,
                    frame: frame,
                    resampler: resampler,
                    timeBase: timeBase,
                    startTimeUs: startTimeUs,
                    sink: sink
                )
            }
            if seekMissReason == nil && !sink.isCancelled() {
                decode(
                    packet: nil,
                    decoder: decoder,
                    frame: frame,
                    resampler: resampler,
                    timeBase: timeBase,
                    startTimeUs: startTimeUs,
                    sink: sink
                )
            }
            resampler.close()
            if let reason = seekMissReason {
                failure = reason
                continue
            }
            if firstUs != nil {
                sampled += 1
            } else if !sink.isCancelled() {
                failure = "no audio frames at \(spotStartMs)ms (readErr=\(lastReadErr), audioPkts=\(audioPacketsSeen), stream=\(streamIndex))"
            }
            sink.onSpotEnd()
        }
        return AudioSyncNativeSpotResult(sampled: sampled, bytes: bytesRead(context), failure: sampled > 0 ? nil : failure)
    }

    private struct EmbeddedTextSubInfo {
        let subtitleOrdinal: Int32
        let language: String?
        let title: String?
        let isAss: Bool
    }

    private func collectEnglishTextSubtitleStreams(_ context: UnsafeMutablePointer<AVFormatContext>) -> [Int: EmbeddedTextSubInfo] {
        var out: [Int: EmbeddedTextSubInfo] = [:]
        var subOrdinal: Int32 = 0
        for index in 0..<Int(context.pointee.nb_streams) {
            guard let stream = context.pointee.streams[index],
                  let parameters = stream.pointee.codecpar,
                  parameters.pointee.codec_type == AVMEDIA_TYPE_SUBTITLE else { continue }
            subOrdinal += 1
            let cid = parameters.pointee.codec_id
            let isAss = cid == AV_CODEC_ID_ASS || cid == AV_CODEC_ID_SSA
            let isText = isAss ||
                cid == AV_CODEC_ID_SUBRIP ||
                cid == AV_CODEC_ID_SRT ||
                cid == AV_CODEC_ID_WEBVTT ||
                cid == AV_CODEC_ID_TEXT ||
                cid == AV_CODEC_ID_MOV_TEXT
            guard isText else { continue }

            var rawLang: String?
            if let entry = av_dict_get(stream.pointee.metadata, "language", nil, 0),
               let val = entry.pointee.value {
                rawLang = String(cString: val)
            }
            let norm = normalizedLanguage(rawLang)
            // Keep English and untagged text subtitle tracks so Dubtitle scoring can match built-in CC/Dub tracks.
            guard norm == nil || norm == "en" else { continue }

            var title: String?
            if let tEntry = av_dict_get(stream.pointee.metadata, "title", nil, 0),
               let tVal = tEntry.pointee.value {
                title = String(cString: tVal)
            }
            out[index] = EmbeddedTextSubInfo(
                subtitleOrdinal: subOrdinal,
                language: rawLang,
                title: title,
                isAss: isAss
            )
        }
        return out
    }

    private func captureEmbeddedSubtitlePacket(
        packet: UnsafeMutablePointer<AVPacket>,
        stream: UnsafeMutablePointer<AVStream>?,
        info: EmbeddedTextSubInfo,
        startTimeUs: Int64
    ) {
        guard let stream, let data = packet.pointee.data, packet.pointee.size > 0 else { return }
        let rawTime = packet.pointee.pts != audioSyncNoTimestamp ? packet.pointee.pts : packet.pointee.dts
        guard rawTime != audioSyncNoTimestamp else { return }
        let subTimeBase = stream.pointee.time_base
        let timeUs = av_rescale_q(rawTime, subTimeBase, microseconds) - startTimeUs
        guard timeUs >= 0 else { return }
        let durUs = packet.pointee.duration > 0
            ? av_rescale_q(packet.pointee.duration, subTimeBase, microseconds)
            : 2_500_000
        let rawBytes = Data(bytes: data, count: Int(packet.pointee.size))
        guard var text = String(data: rawBytes, encoding: .utf8) ?? String(data: rawBytes, encoding: .isoLatin1) else { return }
        if info.isAss {
            // Matroska ASS packet format: ReadOrder,Layer,Style,Name,MarginL,MarginR,MarginV,Effect,Text
            let parts = text.split(separator: ",", maxSplits: 8, omittingEmptySubsequences: false)
            if parts.count == 9 {
                text = String(parts[8])
            }
            text = text.replacingOccurrences(of: "\\N", with: " ").replacingOccurrences(of: "\\n", with: " ")
        }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        AudioSyncNativeRegistry.shared.recordEmbeddedSubtitleCue(
            url: url,
            subtitleId: info.subtitleOrdinal,
            language: info.language,
            title: info.title,
            startUs: timeUs,
            endUs: timeUs + max(500_000, durUs),
            text: trimmed
        )
    }

    private func setNonAudioDiscard(
        _ context: UnsafeMutablePointer<AVFormatContext>,
        audioStreamIndex: Int,
        keepSubtitleStreams: Set<Int> = [],
        discard: AVDiscard
    ) {
        for index in 0..<Int(context.pointee.nb_streams) where index != audioStreamIndex {
            if discard == AVDISCARD_ALL && keepSubtitleStreams.contains(index) {
                context.pointee.streams[index]?.pointee.discard = AVDISCARD_DEFAULT
            } else {
                context.pointee.streams[index]?.pointee.discard = discard
            }
        }
    }

    private func seekToSpot(
        context: UnsafeMutablePointer<AVFormatContext>,
        streamIndex: Int,
        keepSubtitleStreams: Set<Int> = [],
        timeBase: AVRational,
        seekTargetUs: Int64
    ) -> Int32 {
        // Matroska's matroska_read_seek skips streams marked AVDISCARD_ALL when seeking on the
        // default video stream (-1), which causes seeks to fail or jump to 0. Re-enable non-audio
        // streams only for the seek call, then restore AVDISCARD_ALL before reading packets.
        setNonAudioDiscard(context, audioStreamIndex: streamIndex, keepSubtitleStreams: keepSubtitleStreams, discard: AVDISCARD_DEFAULT)
        defer { setNonAudioDiscard(context, audioStreamIndex: streamIndex, keepSubtitleStreams: keepSubtitleStreams, discard: AVDISCARD_ALL) }

        var ret = av_seek_frame(context, -1, seekTargetUs, AVSEEK_FLAG_BACKWARD)
        if ret >= 0 { return ret }

        let streamTarget = av_rescale_q(seekTargetUs, microseconds, timeBase)
        ret = av_seek_frame(context, Int32(streamIndex), streamTarget, AVSEEK_FLAG_BACKWARD)
        if ret >= 0 { return ret }

        ret = avformat_seek_file(context, -1, Int64.min, seekTargetUs, seekTargetUs + 30_000_000, 0)
        if ret >= 0 { return ret }

        return av_seek_frame(context, Int32(streamIndex), streamTarget, AVSEEK_FLAG_ANY)
    }

    private func bytesRead(_ context: UnsafeMutablePointer<AVFormatContext>) -> Int64 {
        guard let io = context.pointee.pb else { return 0 }
        return io.pointee.bytes_read
    }

    private func wantsMore(spotBytes: Int64, readUs: Int64, minSpotMs: Int64, downloadedBytes: Int64, startedAt: Date) -> Bool {
        if readUs <= 0 || readUs >= minSpotMs * 1_000 { return false }
        let streamBytesPerSecond = Double(spotBytes) * 1_000_000.0 / Double(readUs)
        let elapsed = Date().timeIntervalSince(startedAt)
        let downloadBytesPerSecond = elapsed > 0 ? Double(downloadedBytes) / elapsed : 0
        return downloadBytesPerSecond >= audioSyncMinSpeedRatio * streamBytesPerSecond
    }

    private func decode(
        packet: UnsafeMutablePointer<AVPacket>?,
        decoder: UnsafeMutablePointer<AVCodecContext>,
        frame: UnsafeMutablePointer<AVFrame>,
        resampler: AudioSyncResampler,
        timeBase: AVRational,
        startTimeUs: Int64,
        sink: any AudioSyncNativePcmSink
    ) {
        guard avcodec_send_packet(decoder, packet.map { UnsafePointer($0) }) >= 0 else { return }
        while avcodec_receive_frame(decoder, frame) >= 0 {
            defer { av_frame_unref(frame) }
            let sampleCount = frame.pointee.nb_samples
            guard sampleCount > 0 else { continue }
            let bestEffort = frame.pointee.best_effort_timestamp
            let rawTime = bestEffort != audioSyncNoTimestamp ? bestEffort : frame.pointee.pts
            guard rawTime != audioSyncNoTimestamp else { continue }
            let timeUs = av_rescale_q(rawTime, timeBase, microseconds) - startTimeUs
            guard timeUs >= 0 else { continue }
            guard let samples = resampler.convert(frame: frame), !samples.isEmpty else { continue }
            let data = samples.withUnsafeBytes { Data($0) }
            sink.onPcm(samples: data, frames: Int32(samples.count), sampleRate: audioSyncSampleRate, timeUs: timeUs)
        }
    }

    private func chooseAudioStream(_ context: UnsafeMutablePointer<AVFormatContext>) -> Int? {
        let wanted = normalizedLanguage(audioLanguage)
        var first: Int?
        var titleFallback: Int?
        for index in 0..<Int(context.pointee.nb_streams) {
            guard let stream = context.pointee.streams[index],
                  let parameters = stream.pointee.codecpar,
                  parameters.pointee.codec_type == AVMEDIA_TYPE_AUDIO else { continue }
            if first == nil { first = index }
            guard let wanted else { continue }
            if let entry = av_dict_get(stream.pointee.metadata, "language", nil, 0),
               let value = entry.pointee.value,
               normalizedLanguage(String(cString: value)) == wanted {
                return index
            }
            if titleFallback == nil,
               wanted == "en",
               let titleEntry = av_dict_get(stream.pointee.metadata, "title", nil, 0),
               let titleVal = titleEntry.pointee.value {
                let lower = String(cString: titleVal).lowercased()
                if lower.contains("english") || lower.contains("eng") || lower.contains("dub") {
                    titleFallback = index
                }
            }
        }
        if let titleFallback { return titleFallback }
        let best = av_find_best_stream(context, AVMEDIA_TYPE_AUDIO, -1, -1, nil, 0)
        return best >= 0 ? Int(best) : first
    }

    private func normalizedLanguage(_ language: String?) -> String? {
        guard let value = language?.trimmingCharacters(in: .whitespaces).lowercased(), !value.isEmpty,
              !["und", "mul", "zxx", "mis", "unknown"].contains(value) else { return nil }
        guard let primary = value.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) else {
            return nil
        }
        switch primary {
        case "eng", "english": return "en"
        case "jpn", "japanese": return "ja"
        case "spa", "spanish": return "es"
        case "fre", "fra", "french": return "fr"
        case "deu", "ger", "german": return "de"
        case "ita", "italian": return "it"
        case "por", "portuguese": return "pt"
        case "rus", "russian": return "ru"
        case "kor", "korean": return "ko"
        case "zho", "chi", "chinese": return "zh"
        case "ara", "arabic": return "ar"
        case "hin", "hindi": return "hi"
        case "tur", "turkish": return "tr"
        case "pol", "polish": return "pl"
        case "nld", "dut", "dutch": return "nl"
        case "swe", "swedish": return "sv"
        case "nor", "norwegian": return "no"
        case "dan", "danish": return "da"
        case "fin", "finnish": return "fi"
        case "ces", "cze", "czech": return "cs"
        case "hun", "hungarian": return "hu"
        case "ron", "rum", "romanian": return "ro"
        case "ell", "gre", "greek": return "el"
        case "heb", "hebrew": return "he"
        case "vie", "vietnamese": return "vi"
        case "tha", "thai": return "th"
        case "ind", "indonesian": return "id"
        case "ukr", "ukrainian": return "uk"
        default: return primary
        }
    }
}

private final class AudioSyncResampler {
    private var context: OpaquePointer?
    private var inputRate: Int32 = 0
    private var inputFormat: Int32 = -1
    private var inputChannels: Int32 = 0

    func convert(frame: UnsafeMutablePointer<AVFrame>) -> [Float]? {
        let rate = frame.pointee.sample_rate
        let format = frame.pointee.format
        let channels = frame.pointee.ch_layout.nb_channels
        guard rate > 0, channels > 0 else { return nil }
        if context == nil || rate != inputRate || format != inputFormat || channels != inputChannels {
            close()
            guard open(frame: frame) else { return nil }
            inputRate = rate
            inputFormat = format
            inputChannels = channels
        }
        let inputCount = frame.pointee.nb_samples
        let capacity = swr_get_out_samples(context, inputCount)
        guard capacity > 0, let extended = frame.pointee.extended_data else { return nil }
        var output = [Float](repeating: 0, count: Int(capacity))
        let produced: Int32 = output.withUnsafeMutableBytes { raw -> Int32 in
            var outputPointer: UnsafeMutablePointer<UInt8>? = raw.baseAddress?.assumingMemoryBound(to: UInt8.self)
            let input = UnsafeRawPointer(extended).assumingMemoryBound(to: UnsafePointer<UInt8>?.self)
            return swr_convert(context, &outputPointer, capacity, input, inputCount)
        }
        guard produced > 0 else { return nil }
        return Array(output.prefix(Int(produced)))
    }

    func close() {
        if context != nil { swr_free(&context) }
        context = nil
    }

    private func open(frame: UnsafeMutablePointer<AVFrame>) -> Bool {
        var outputLayout = AVChannelLayout()
        var inputLayout = AVChannelLayout()
        defer {
            av_channel_layout_uninit(&outputLayout)
            av_channel_layout_uninit(&inputLayout)
        }
        av_channel_layout_default(&outputLayout, 1)
        if frame.pointee.ch_layout.order != AV_CHANNEL_ORDER_UNSPEC {
            guard av_channel_layout_copy(&inputLayout, &frame.pointee.ch_layout) >= 0 else { return false }
        } else {
            av_channel_layout_default(&inputLayout, frame.pointee.ch_layout.nb_channels)
        }
        var created: OpaquePointer?
        let status = swr_alloc_set_opts2(
            &created,
            &outputLayout,
            AV_SAMPLE_FMT_FLT,
            audioSyncSampleRate,
            &inputLayout,
            AVSampleFormat(rawValue: frame.pointee.format),
            frame.pointee.sample_rate,
            0,
            nil
        )
        guard status >= 0, created != nil, swr_init(created) >= 0 else {
            swr_free(&created)
            return false
        }
        context = created
        return true
    }

    deinit {
        close()
    }
}

final class AudioSyncSherpaRecognizer: NSObject, AudioSyncNativeRecognizer {
    private let lock = NSLock()
    private var recognizer: OpaquePointer?
    private let supportsHotwords: Bool

    init?(encoder: String, decoder: String, joiner: String, tokens: String, threads: Int32, provider: String, modelType: String) {
        let resolvedType = modelType.isEmpty ? "transducer" : modelType
        let useBeamSearch = resolvedType == "nemo_transducer"
        let decodingMethod = useBeamSearch ? "modified_beam_search" : "greedy_search"
        let strings = [encoder, decoder, joiner, tokens, provider, resolvedType, decodingMethod].map { strdup($0) }
        defer { strings.forEach { free($0) } }
        var config = SherpaOnnxOfflineRecognizerConfig()
        config.feat_config.sample_rate = audioSyncSampleRate
        config.feat_config.feature_dim = 80
        config.model_config.transducer.encoder = UnsafePointer(strings[0])
        config.model_config.transducer.decoder = UnsafePointer(strings[1])
        config.model_config.transducer.joiner = UnsafePointer(strings[2])
        config.model_config.tokens = UnsafePointer(strings[3])
        config.model_config.num_threads = threads
        config.model_config.provider = UnsafePointer(strings[4])
        config.model_config.model_type = UnsafePointer(strings[5])
        config.decoding_method = UnsafePointer(strings[6])
        config.max_active_paths = 4
        if useBeamSearch {
            config.hotwords_score = 1.25
        }
        guard let created = SherpaOnnxCreateOfflineRecognizer(&config) else { return nil }
        recognizer = created
        supportsHotwords = useBeamSearch
        super.init()
    }

    func transcribe(samples: Data, frames: Int32) -> AudioSyncNativeTranscript {
        transcribeWithHotwords(samples: samples, frames: frames, hotwords: "")
    }

    func transcribeWithHotwords(samples: Data, frames: Int32, hotwords: String) -> AudioSyncNativeTranscript {
        lock.lock()
        defer { lock.unlock() }
        let empty = AudioSyncNativeTranscript(tokens: [], timestamps: [])
        guard let recognizer, frames > 0 else { return empty }
        let stream: OpaquePointer?
        if supportsHotwords && !hotwords.isEmpty {
            stream = hotwords.withCString { cStr in
                SherpaOnnxCreateOfflineStreamWithHotwords(recognizer, cStr)
            } ?? SherpaOnnxCreateOfflineStream(recognizer)
        } else {
            stream = SherpaOnnxCreateOfflineStream(recognizer)
        }
        guard let stream else { return empty }
        defer { SherpaOnnxDestroyOfflineStream(stream) }
        samples.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: Float.self) else { return }
            SherpaOnnxAcceptWaveformOffline(stream, audioSyncSampleRate, base, frames)
        }
        SherpaOnnxDecodeOfflineStream(recognizer, stream)
        guard let result = SherpaOnnxGetOfflineStreamResult(stream) else { return empty }
        defer { SherpaOnnxDestroyOfflineRecognizerResult(result) }
        let count = Int(result.pointee.count)
        var tokens: [String] = []
        var timestamps: [KotlinDouble] = []
        if let array = result.pointee.tokens_arr {
            for index in 0..<count {
                tokens.append(array[index].map { String(cString: $0) } ?? "")
            }
        }
        if let times = result.pointee.timestamps {
            for index in 0..<count {
                timestamps.append(KotlinDouble(value: Double(times[index])))
            }
        }
        return AudioSyncNativeTranscript(tokens: tokens, timestamps: timestamps)
    }

    func close() {
        lock.lock()
        defer { lock.unlock() }
        if let recognizer {
            SherpaOnnxDestroyOfflineRecognizer(recognizer)
        }
        recognizer = nil
    }

    deinit {
        if let recognizer {
            SherpaOnnxDestroyOfflineRecognizer(recognizer)
        }
    }
}

private final class AudioSyncModelDownload: NSObject, URLSessionDownloadDelegate {
    private let url: String
    private let destinationPath: String
    private let expectedSize: Int64
    private let sha256: String
    private let progress: any AudioSyncNativeDownloadProgress
    private let finished = DispatchSemaphore(value: 0)
    private var downloadedFile: URL?
    private var failure: String?
    private var lastReported: Int64 = 0

    init(url: String, destinationPath: String, expectedSize: Int64, sha256: String, progress: any AudioSyncNativeDownloadProgress) {
        self.url = url
        self.destinationPath = destinationPath
        self.expectedSize = expectedSize
        self.sha256 = sha256
        self.progress = progress
    }

    func run() -> String? {
        guard let source = URL(string: url) else { return "invalid model URL" }
        let fileManager = FileManager.default
        let destination = URL(fileURLWithPath: destinationPath)
        let directory = destination.deletingLastPathComponent()
        do {
            try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
        } catch {
            return error.localizedDescription
        }
        let session = URLSession(configuration: .default, delegate: self, delegateQueue: nil)
        session.downloadTask(with: source).resume()
        finished.wait()
        session.finishTasksAndInvalidate()
        if let failure { return failure }
        guard let file = downloadedFile else { return "model download failed" }
        defer { try? fileManager.removeItem(at: file) }
        guard let handle = try? FileHandle(forReadingFrom: file) else { return "could not read the downloaded model file" }
        var hasher = SHA256()
        var size: Int64 = 0
        while true {
            let chunk = handle.readData(ofLength: 1 << 20)
            if chunk.isEmpty { break }
            size += Int64(chunk.count)
            hasher.update(data: chunk)
        }
        try? handle.close()
        guard size == expectedSize else { return "Model file size \(size) != \(expectedSize)" }
        let hash = hasher.finalize().map { String(format: "%02x", $0) }.joined()
        guard hash == sha256 else { return "Model file checksum mismatch" }
        do {
            if fileManager.fileExists(atPath: destination.path) {
                try fileManager.removeItem(at: destination)
            }
            try fileManager.moveItem(at: file, to: destination)
        } catch {
            return error.localizedDescription
        }
        var excluded = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? excluded.setResourceValues(values)
        progress.onBytes(written: size)
        return nil
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        if let response = downloadTask.response as? HTTPURLResponse, !(200..<300).contains(response.statusCode) {
            failure = "HTTP \(response.statusCode)"
            return
        }
        let copy = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        do {
            try FileManager.default.moveItem(at: location, to: copy)
            downloadedFile = copy
        } catch {
            failure = error.localizedDescription
        }
    }

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        if totalBytesWritten > expectedSize {
            failure = "Model file exceeds expected size"
            downloadTask.cancel()
            return
        }
        if totalBytesWritten - lastReported >= 512 * 1_024 {
            lastReported = totalBytesWritten
            progress.onBytes(written: totalBytesWritten)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error, failure == nil {
            failure = error.localizedDescription
        }
        finished.signal()
    }
}

/// Experimental low-power iOS look-ahead keyframe scanner for Flagship #3 (Adult Content Scene Skipping).
/// Decodes only I-frames (`AVDISCARD_NONKEY`), inspects raw YUV420P/YUV420P10Luma+Chroma planes with
/// zero pixel conversion, and requires >= 3 consecutive high skin-exposure frames spanning >= 5 s
/// (excluding close-up talking faces concentrated in the top third of the frame).
private final class SiftVisualSceneScanner {
    private let url: String
    private let headers: [String: String]
    private let microseconds = AVRational(num: 1, den: 1_000_000)

    init(url: String, headers: [String: String]) {
        self.url = url
        self.headers = headers
    }

    func scan(startMs: Int64, endMs: Int64) -> AudioSyncNativeVisualDetection? {
        guard endMs > startMs + 4_000 else { return nil }
        var formatContext: UnsafeMutablePointer<AVFormatContext>?
        var options: OpaquePointer?
        let userAgent = headers.first { $0.key.caseInsensitiveCompare("User-Agent") == .orderedSame }?.value
        let headerText = headers
            .filter { $0.key.caseInsensitiveCompare("User-Agent") != .orderedSame }
            .map { "\($0.key): \($0.value)\r\n" }
            .joined()
        if !headerText.isEmpty { av_dict_set(&options, "headers", headerText, 0) }
        if let userAgent { av_dict_set(&options, "user_agent", userAgent, 0) }
        av_dict_set(&options, "rw_timeout", "10000000", 0)
        let opened = avformat_open_input(&formatContext, url, nil, &options)
        av_dict_free(&options)
        guard opened >= 0, let context = formatContext else { return nil }
        defer { avformat_close_input(&formatContext) }
        guard avformat_find_stream_info(context, nil) >= 0 else { return nil }

        let videoIdx = Int(av_find_best_stream(context, AVMEDIA_TYPE_VIDEO, -1, -1, nil, 0))
        guard videoIdx >= 0,
              let stream = context.pointee.streams[videoIdx],
              let params = stream.pointee.codecpar,
              let codec = avcodec_find_decoder(params.pointee.codec_id) else {
            return nil
        }
        // Discard all non-video streams to keep I/O minimal.
        let streamCount = Int(context.pointee.nb_streams)
        for i in 0..<streamCount where i != videoIdx {
            context.pointee.streams[i]?.pointee.discard = AVDISCARD_ALL
        }

        var codecContext = avcodec_alloc_context3(codec)
        defer { avcodec_free_context(&codecContext) }
        guard let decoder = codecContext,
              avcodec_parameters_to_context(decoder, params) >= 0 else {
            return nil
        }
        decoder.pointee.skip_frame = AVDISCARD_NONKEY
        decoder.pointee.thread_count = 2
        guard avcodec_open2(decoder, codec, nil) >= 0 else { return nil }

        let startTimeUs: Int64 = context.pointee.start_time != audioSyncNoTimestamp ? context.pointee.start_time : 0
        let targetUs = startMs * 1_000 + startTimeUs
        _ = av_seek_frame(context, -1, targetUs, AVSEEK_FLAG_BACKWARD)
        avcodec_flush_buffers(decoder)

        var packetStorage = av_packet_alloc()
        var frameStorage = av_frame_alloc()
        defer {
            av_packet_free(&packetStorage)
            av_frame_free(&frameStorage)
        }
        guard let packet = packetStorage, let frame = frameStorage else { return nil }

        let timeBase = stream.pointee.time_base
        var framesDecoded = 0
        var runStartMs: Int64?
        var runEndMs: Int64 = 0
        var runHits = 0
        var runRatioSum: Double = 0.0
        var bestStartMs: Int64 = 0
        var bestEndMs: Int64 = 0
        var bestConf: Float = 0.0

        while framesDecoded < 24 {
            if ProcessInfo.processInfo.thermalState == .serious || ProcessInfo.processInfo.thermalState == .critical {
                break
            }
            if av_read_frame(context, packet) < 0 { break }
            defer { av_packet_unref(packet) }
            guard Int(packet.pointee.stream_index) == videoIdx else { continue }
            guard (packet.pointee.flags & AV_PKT_FLAG_KEY) != 0 else { continue }

            let rawTime = packet.pointee.pts != audioSyncNoTimestamp ? packet.pointee.pts : packet.pointee.dts
            guard rawTime != audioSyncNoTimestamp else { continue }
            let timeMs = (av_rescale_q(rawTime, timeBase, microseconds) - startTimeUs) / 1_000
            if timeMs < startMs - 4_000 { continue }
            if timeMs > endMs + 2_000 { break }

            guard avcodec_send_packet(decoder, packet) >= 0 else { continue }
            while avcodec_receive_frame(decoder, frame) == 0 {
                framesDecoded += 1
                if let score = evaluateSkinExposure(frame) {
                    if score >= 0.42 {
                        if runStartMs == nil { runStartMs = timeMs }
                        runEndMs = timeMs
                        runHits += 1
                        runRatioSum += score
                        if runHits >= 3, let rs = runStartMs, (runEndMs - rs) >= 4_500 {
                            let conf = Float(min(0.92, (runRatioSum / Double(runHits)) * 1.45))
                            if conf > bestConf {
                                bestConf = conf
                                bestStartMs = rs
                                bestEndMs = runEndMs
                            }
                        }
                    } else {
                        runStartMs = nil
                        runHits = 0
                        runRatioSum = 0.0
                    }
                }
                av_frame_unref(frame)
            }
        }

        if bestConf >= 0.70 && bestEndMs > bestStartMs + 4_000 {
            return AudioSyncNativeVisualDetection(startMs: bestStartMs, endMs: bestEndMs, confidence: bestConf)
        }
        return nil
    }

    /// Zero-copy YCbCr skin-exposure estimator over the central 70% frame region.
    /// Rejects close-up talking faces (skin concentrated in top third) and dark/monochrome frames.
    private func evaluateSkinExposure(_ frame: UnsafeMutablePointer<AVFrame>) -> Double? {
        let fmt = frame.pointee.format
        let is8Bit = (fmt == AV_PIX_FMT_YUV420P.rawValue || fmt == AV_PIX_FMT_YUVJ420P.rawValue)
        let is10Bit = (fmt == AV_PIX_FMT_YUV420P10LE.rawValue)
        guard is8Bit || is10Bit else { return nil }
        let width = Int(frame.pointee.width)
        let height = Int(frame.pointee.height)
        guard width >= 64, height >= 64,
              let yPlane = frame.pointee.data.0,
              let uPlane = frame.pointee.data.1,
              let vPlane = frame.pointee.data.2 else {
            return nil
        }
        let yStride = Int(frame.pointee.linesize.0)
        let uStride = Int(frame.pointee.linesize.1)
        let vStride = Int(frame.pointee.linesize.2)
        guard yStride > 0, uStride > 0, vStride > 0 else { return nil }

        let cw = width / 2
        let ch = height / 2
        let xMin = cw * 15 / 100
        let xMax = cw * 85 / 100
        let yMin = ch * 12 / 100
        let yMax = ch * 92 / 100
        let topThirdY = ch * 38 / 100
        let stepX = max(1, (xMax - xMin) / 28)
        let stepY = max(1, (yMax - yMin) / 18)

        var total = 0
        var skin = 0
        var topSkin = 0

        var cy = yMin
        while cy < yMax {
            let ly = cy * 2
            var cx = xMin
            while cx < xMax {
                let lx = cx * 2
                let yVal: Int
                let cbVal: Int
                let crVal: Int
                if is8Bit {
                    yVal = Int(yPlane[ly * yStride + lx])
                    cbVal = Int(uPlane[cy * uStride + cx])
                    crVal = Int(vPlane[cy * vStride + cx])
                } else {
                    let yOff = ly * yStride + lx * 2
                    let uOff = cy * uStride + cx * 2
                    let vOff = cy * vStride + cx * 2
                    if lx * 2 + 1 >= yStride || cx * 2 + 1 >= uStride || cx * 2 + 1 >= vStride {
                        cx += stepX
                        continue
                    }
                    let y10 = Int(yPlane[yOff]) | (Int(yPlane[yOff + 1]) << 8)
                    let u10 = Int(uPlane[uOff]) | (Int(uPlane[uOff + 1]) << 8)
                    let v10 = Int(vPlane[vOff]) | (Int(vPlane[vOff + 1]) << 8)
                    yVal = y10 >> 2
                    cbVal = u10 >> 2
                    crVal = v10 >> 2
                }
                total += 1
                // Chai & Ngan YCbCr skin locus (excludes very dark & clipped highlights)
                if yVal >= 55 && yVal <= 235 && cbVal >= 80 && cbVal <= 125 && crVal >= 135 && crVal <= 172 {
                    skin += 1
                    if cy < topThirdY { topSkin += 1 }
                }
                cx += stepX
            }
            cy += stepY
        }
        guard total >= 40, skin > 0 else { return 0.0 }
        // Close-up talking face filter: if >68% of skin sits in top third, treat as face shot.
        if Double(topSkin) / Double(skin) > 0.68 { return 0.0 }
        return Double(skin) / Double(total)
    }
}

/// Lightweight single-keyframe seek thumbnail grabber for iOS (224x126 JPEG, zero extra frameworks).
private enum SiftSeekThumbnailGrabber {
    static func grab(url: String, headers: [String: String], positionMs: Int64) -> Data? {
        guard url.lowercased().hasPrefix("http://") || url.lowercased().hasPrefix("https://") else { return nil }
        var formatContext: UnsafeMutablePointer<AVFormatContext>?
        var options: OpaquePointer?
        let userAgent = headers.first { $0.key.caseInsensitiveCompare("User-Agent") == .orderedSame }?.value
        let headerText = headers
            .filter { $0.key.caseInsensitiveCompare("User-Agent") != .orderedSame }
            .map { "\($0.key): \($0.value)\r\n" }
            .joined()
        if !headerText.isEmpty { av_dict_set(&options, "headers", headerText, 0) }
        if let userAgent { av_dict_set(&options, "user_agent", userAgent, 0) }
        av_dict_set(&options, "rw_timeout", "6000000", 0)
        let opened = avformat_open_input(&formatContext, url, nil, &options)
        av_dict_free(&options)
        guard opened >= 0, let context = formatContext else { return nil }
        defer { avformat_close_input(&formatContext) }
        guard avformat_find_stream_info(context, nil) >= 0 else { return nil }

        let videoIdx = Int(av_find_best_stream(context, AVMEDIA_TYPE_VIDEO, -1, -1, nil, 0))
        guard videoIdx >= 0,
              let stream = context.pointee.streams[videoIdx],
              let params = stream.pointee.codecpar,
              let codec = avcodec_find_decoder(params.pointee.codec_id) else {
            return nil
        }
        let streamCount = Int(context.pointee.nb_streams)
        for i in 0..<streamCount where i != videoIdx {
            context.pointee.streams[i]?.pointee.discard = AVDISCARD_ALL
        }

        var codecContext = avcodec_alloc_context3(codec)
        defer { avcodec_free_context(&codecContext) }
        guard let decoder = codecContext,
              avcodec_parameters_to_context(decoder, params) >= 0 else { return nil }
        decoder.pointee.skip_frame = AVDISCARD_NONKEY
        decoder.pointee.thread_count = 2
        guard avcodec_open2(decoder, codec, nil) >= 0 else { return nil }

        let startTimeUs: Int64 = context.pointee.start_time != audioSyncNoTimestamp ? context.pointee.start_time : 0
        let targetUs = max(0, positionMs) * 1_000 + startTimeUs
        _ = av_seek_frame(context, -1, targetUs, AVSEEK_FLAG_BACKWARD)
        avcodec_flush_buffers(decoder)

        var packetStorage = av_packet_alloc()
        var frameStorage = av_frame_alloc()
        defer {
            av_packet_free(&packetStorage)
            av_frame_free(&frameStorage)
        }
        guard let packet = packetStorage, let frame = frameStorage else { return nil }

        var reads = 0
        while reads < 120 {
            reads += 1
            if av_read_frame(context, packet) < 0 { break }
            defer { av_packet_unref(packet) }
            guard Int(packet.pointee.stream_index) == videoIdx else { continue }
            guard (packet.pointee.flags & AV_PKT_FLAG_KEY) != 0 else { continue }
            guard avcodec_send_packet(decoder, packet) >= 0 else { continue }
            if avcodec_receive_frame(decoder, frame) == 0 {
                defer { av_frame_unref(frame) }
                return encodeYuvFrameToJpeg(frame, targetW: 224, targetH: 126)
            }
        }
        return nil
    }

    private static func encodeYuvFrameToJpeg(_ frame: UnsafeMutablePointer<AVFrame>, targetW: Int, targetH: Int) -> Data? {
        let fmt = frame.pointee.format
        let is8Bit = (fmt == AV_PIX_FMT_YUV420P.rawValue || fmt == AV_PIX_FMT_YUVJ420P.rawValue)
        let is10Bit = (fmt == AV_PIX_FMT_YUV420P10LE.rawValue)
        guard is8Bit || is10Bit else { return nil }
        let srcW = Int(frame.pointee.width)
        let srcH = Int(frame.pointee.height)
        guard srcW >= 32, srcH >= 32,
              let yPlane = frame.pointee.data.0,
              let uPlane = frame.pointee.data.1,
              let vPlane = frame.pointee.data.2 else { return nil }
        let yStride = Int(frame.pointee.linesize.0)
        let uStride = Int(frame.pointee.linesize.1)
        let vStride = Int(frame.pointee.linesize.2)
        guard yStride > 0, uStride > 0, vStride > 0 else { return nil }

        var rgba = [UInt8](repeating: 255, count: targetW * targetH * 4)
        for dy in 0..<targetH {
            let sy = (dy * srcH) / targetH
            let cy = sy / 2
            for dx in 0..<targetW {
                let sx = (dx * srcW) / targetW
                let cx = sx / 2
                let yVal: Int
                let uVal: Int
                let vVal: Int
                if is8Bit {
                    yVal = Int(yPlane[sy * yStride + sx])
                    uVal = Int(uPlane[cy * uStride + cx]) - 128
                    vVal = Int(vPlane[cy * vStride + cx]) - 128
                } else {
                    if sx * 2 + 1 >= yStride || cx * 2 + 1 >= uStride || cx * 2 + 1 >= vStride {
                        continue
                    }
                    let yOff = sy * yStride + sx * 2
                    let uOff = cy * uStride + cx * 2
                    let vOff = cy * vStride + cx * 2
                    yVal = (Int(yPlane[yOff]) | (Int(yPlane[yOff + 1]) << 8)) >> 2
                    uVal = ((Int(uPlane[uOff]) | (Int(uPlane[uOff + 1]) << 8)) >> 2) - 128
                    vVal = ((Int(vPlane[vOff]) | (Int(vPlane[vOff + 1]) << 8)) >> 2) - 128
                }
                let c = yVal - 16
                let r = min(255, max(0, (298 * c + 409 * vVal + 128) >> 8))
                let g = min(255, max(0, (298 * c - 100 * uVal - 208 * vVal + 128) >> 8))
                let b = min(255, max(0, (298 * c + 516 * uVal + 128) >> 8))
                let dst = (dy * targetW + dx) * 4
                rgba[dst] = UInt8(r)
                rgba[dst + 1] = UInt8(g)
                rgba[dst + 2] = UInt8(b)
                rgba[dst + 3] = 255
            }
        }
        let colorSpace = CGColorSpaceCreateDeviceRGB()
        let bitmapInfo = CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue)
        return rgba.withUnsafeMutableBytes { buf -> Data? in
            guard let ptr = buf.baseAddress,
                  let ctx = CGContext(
                      data: ptr,
                      width: targetW,
                      height: targetH,
                      bitsPerComponent: 8,
                      bytesPerRow: targetW * 4,
                      space: colorSpace,
                      bitmapInfo: bitmapInfo.rawValue
                  ),
                  let cgImage = ctx.makeImage() else { return nil }
            return UIImage(cgImage: cgImage).jpegData(compressionQuality: 0.72)
        }
    }
}
