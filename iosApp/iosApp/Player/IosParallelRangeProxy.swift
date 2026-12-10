import Darwin
import Foundation

/// Local loopback HTTP Range proxy for libmpv on iOS that fetches upcoming byte chunks across
/// multiple simultaneous `URLSession` connections (`Range: bytes=...`) and streams them as they arrive.
///
/// Safety guarantees:
/// - Probes the upstream URL with `Range: bytes=0-0` first; if the server doesn't support `206`
///   byte ranges or is HLS/DASH/loopback, returns `nil` so mpv loads the original URL directly.
/// - Token-authenticated on `127.0.0.1` ephemeral port; sets `SO_NOSIGPIPE` on all sockets.
/// - Bounded in-memory chunk cache (<= ~96 MB) with immediate cancellation of stale downloads on seek.
final class IosParallelRangeProxy {
    private static let maxMemoryBudgetBytes: Int64 = 96 * 1024 * 1024
    private static let probeTimeoutSeconds: TimeInterval = 4.0

    private let upstreamUrl: URL
    private let headers: [String: String]
    private let connections: Int
    private let chunkSize: Int64
    private let totalSize: Int64
    private let contentType: String
    private let token: String

    private let listenFd: Int32
    private let port: Int
    private let acceptQueue = DispatchQueue(label: "NuvioParallelProxyAccept", qos: .userInitiated)
    private let clientQueue = DispatchQueue(label: "NuvioParallelProxyClient", qos: .userInitiated, attributes: .concurrent)

    private let stateLock = NSLock()
    private var stopped = false
    private let chunkManager: ParallelChunkManager

    var localUrlString: String {
        "http://127.0.0.1:\(port)/stream?token=\(token)"
    }

    var summaryDescription: String {
        let totalMb = totalSize / (1024 * 1024)
        let chunkKb = chunkSize / 1024
        return "\(connections)x\(chunkKb)KB (\(totalMb)MB)"
    }

    /// Probes [urlString] synchronously (short timeout) and starts a local proxy if the server
    /// supports HTTP byte ranges. Returns `nil` to fall back to direct libmpv streaming.
    static func startIfSupported(
        urlString: String,
        headers: [String: String],
        connections: Int,
        chunkSizeKb: Int
    ) -> IosParallelRangeProxy? {
        guard let url = URL(string: urlString),
              let scheme = url.scheme?.lowercased(),
              scheme == "http" || scheme == "https" else {
            return nil
        }
        if let host = url.host?.lowercased(),
           host == "localhost" || host == "127.0.0.1" || host == "::1" {
            return nil
        }
        let pathLower = url.path.lowercased()
        if pathLower.hasSuffix(".m3u8") || pathLower.hasSuffix(".mpd") ||
            pathLower.hasSuffix(".ism") || pathLower.hasSuffix(".isml") {
            return nil
        }

        let clampedConnections = max(2, min(12, connections))
        let clampedChunkBytes = Int64(max(512, min(16_384, chunkSizeKb))) * 1024

        guard let probe = probeRangeSupport(url: url, headers: headers),
              probe.totalSize > clampedChunkBytes else {
            return nil
        }

        return IosParallelRangeProxy(
            upstreamUrl: probe.finalUrl,
            headers: headers,
            connections: clampedConnections,
            chunkSize: clampedChunkBytes,
            totalSize: probe.totalSize,
            contentType: probe.contentType
        )
    }

    private struct ProbeResult {
        let finalUrl: URL
        let totalSize: Int64
        let contentType: String
    }

    private static func probeRangeSupport(url: URL, headers: [String: String]) -> ProbeResult? {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = probeTimeoutSeconds
        config.timeoutIntervalForResource = probeTimeoutSeconds + 2.0
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let session = URLSession(configuration: config)
        defer { session.invalidateAndCancel() }

        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        for (key, value) in headers {
            if key.caseInsensitiveCompare("Range") == .orderedSame { continue }
            request.setValue(value, forHTTPHeaderField: key)
        }
        request.setValue("bytes=0-0", forHTTPHeaderField: "Range")

        let semaphore = DispatchSemaphore(value: 0)
        var probeResult: ProbeResult?
        let task = session.dataTask(with: request) { _, response, error in
            defer { semaphore.signal() }
            guard error == nil,
                  let http = response as? HTTPURLResponse,
                  http.statusCode == 206,
                  let contentRange = http.value(forHTTPHeaderField: "Content-Range"),
                  let total = parseTotalSize(contentRange: contentRange),
                  total > 0 else {
                return
            }
            let finalUrl = http.url ?? url
            let mime = http.value(forHTTPHeaderField: "Content-Type") ?? "application/octet-stream"
            probeResult = ProbeResult(finalUrl: finalUrl, totalSize: total, contentType: mime)
        }
        task.resume()
        if semaphore.wait(timeout: .now() + probeTimeoutSeconds + 1.0) == .timedOut {
            task.cancel()
            return nil
        }
        return probeResult
    }

    private static func parseTotalSize(contentRange: String) -> Int64? {
        guard let slashIndex = contentRange.lastIndex(of: "/") else { return nil }
        let suffix = contentRange[contentRange.index(after: slashIndex)...].trimmingCharacters(in: .whitespaces)
        guard suffix != "*", let total = Int64(suffix), total > 0 else { return nil }
        return total
    }

    private init?(
        upstreamUrl: URL,
        headers: [String: String],
        connections: Int,
        chunkSize: Int64,
        totalSize: Int64,
        contentType: String
    ) {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }

        var reuse: Int32 = 1
        Darwin.setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        var nosig: Int32 = 1
        Darwin.setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &nosig, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = in_port_t(0)
        addr.sin_addr = in_addr(s_addr: UInt32(INADDR_LOOPBACK).bigEndian)

        let bindResult = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                Darwin.bind(fd, sockPtr, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindResult == 0, Darwin.listen(fd, 16) == 0 else {
            Darwin.close(fd)
            return nil
        }

        var boundAddr = sockaddr_in()
        var boundLen = socklen_t(MemoryLayout<sockaddr_in>.size)
        let nameResult = withUnsafeMutablePointer(to: &boundAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                Darwin.getsockname(fd, sockPtr, &boundLen)
            }
        }
        guard nameResult == 0 else {
            Darwin.close(fd)
            return nil
        }

        let boundPort = Int(UInt16(bigEndian: boundAddr.sin_port))
        guard boundPort > 0 else {
            Darwin.close(fd)
            return nil
        }

        let budgetChunks = max(4, Int(Self.maxMemoryBudgetBytes / max(chunkSize, 1)))
        let maxCachedChunks = min(max(connections + 2, 6), budgetChunks)

        self.upstreamUrl = upstreamUrl
        self.headers = headers
        self.connections = connections
        self.chunkSize = chunkSize
        self.totalSize = totalSize
        self.contentType = contentType
        self.token = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        self.listenFd = fd
        self.port = boundPort
        self.chunkManager = ParallelChunkManager(
            upstreamUrl: upstreamUrl,
            headers: headers,
            totalSize: totalSize,
            chunkSize: chunkSize,
            connections: connections,
            maxCachedChunks: maxCachedChunks
        )

        acceptQueue.async { [weak self] in
            self?.acceptLoop()
        }
    }

    func stop() {
        stateLock.lock()
        if stopped {
            stateLock.unlock()
            return
        }
        stopped = true
        stateLock.unlock()

        Darwin.shutdown(listenFd, SHUT_RDWR)
        Darwin.close(listenFd)
        chunkManager.stopAll()
    }

    deinit {
        stop()
    }

    private func isStopped() -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return stopped
    }

    private func acceptLoop() {
        while !isStopped() {
            var clientAddr = sockaddr_in()
            var clientLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let clientFd = withUnsafeMutablePointer(to: &clientAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { sockPtr in
                    Darwin.accept(listenFd, sockPtr, &clientLen)
                }
            }
            if clientFd < 0 {
                if isStopped() { break }
                if errno == EINTR { continue }
                break
            }
            var nosig: Int32 = 1
            Darwin.setsockopt(clientFd, SOL_SOCKET, SO_NOSIGPIPE, &nosig, socklen_t(MemoryLayout<Int32>.size))
            clientQueue.async { [weak self] in
                self?.handleClient(clientFd)
            }
        }
    }

    private func handleClient(_ clientFd: Int32) {
        defer { Darwin.close(clientFd) }
        guard let requestHead = readHttpRequestHead(clientFd) else { return }
        let lines = requestHead.components(separatedBy: "\r\n")
        guard let requestLine = lines.first else { return }
        let parts = requestLine.split(separator: " ")
        guard parts.count >= 2 else { return }
        let method = String(parts[0]).uppercased()
        let path = String(parts[1])
        guard path.contains("token=\(token)") else {
            writeSimpleStatus(clientFd, status: "403 Forbidden")
            return
        }
        guard method == "GET" || method == "HEAD" else {
            writeSimpleStatus(clientFd, status: "405 Method Not Allowed")
            return
        }

        var rangeHeader: String?
        for line in lines.dropFirst() {
            if let colon = line.firstIndex(of: ":") {
                let name = line[..<colon].trimmingCharacters(in: .whitespaces)
                if name.caseInsensitiveCompare("Range") == .orderedSame {
                    rangeHeader = line[line.index(after: colon)...].trimmingCharacters(in: .whitespaces)
                    break
                }
            }
        }

        let isRangeRequest = rangeHeader != nil
        let (reqStart, reqEnd): (Int64, Int64)
        if let rangeHeader {
            guard let parsed = parseByteRange(rangeHeader, totalSize: totalSize) else {
                writeSimpleStatus(clientFd, status: "416 Range Not Satisfiable", extra: "Content-Range: bytes */\(totalSize)\r\n")
                return
            }
            (reqStart, reqEnd) = parsed
        } else {
            (reqStart, reqEnd) = (0, totalSize - 1)
        }

        let responseLength = reqEnd - reqStart + 1
        var headerText: String
        if isRangeRequest {
            headerText = "HTTP/1.1 206 Partial Content\r\n"
            headerText += "Content-Range: bytes \(reqStart)-\(reqEnd)/\(totalSize)\r\n"
        } else {
            headerText = "HTTP/1.1 200 OK\r\n"
        }
        headerText += "Accept-Ranges: bytes\r\n"
        headerText += "Content-Type: \(contentType)\r\n"
        headerText += "Content-Length: \(responseLength)\r\n"
        headerText += "Connection: close\r\n\r\n"

        guard let headerData = headerText.data(using: .utf8),
              writeAll(clientFd, data: headerData) else {
            return
        }
        if method == "HEAD" { return }

        var cursor = reqStart
        while cursor <= reqEnd && !isStopped() {
            let chunkIndex = cursor / chunkSize
            let entry = chunkManager.ensureChunkAndPrefetch(chunkIndex: chunkIndex)
            let chunkOffset = Int(cursor - entry.startOffset)
            let maxToWrite = Int(min(reqEnd - cursor + 1, entry.endOffset - cursor + 1))

            guard let slice = entry.waitForSlice(fromOffset: chunkOffset, maxBytes: maxToWrite, isStopped: { self.isStopped() }) else {
                break
            }
            if slice.isEmpty { break }
            if !writeAll(clientFd, data: slice) {
                break
            }
            cursor += Int64(slice.count)
        }
    }

    private func parseByteRange(_ header: String, totalSize: Int64) -> (Int64, Int64)? {
        let trimmed = header.trimmingCharacters(in: .whitespaces)
        guard trimmed.lowercased().hasPrefix("bytes=") else { return nil }
        let spec = String(trimmed.dropFirst(6)).split(separator: ",").first.map(String.init) ?? ""
        let bounds = spec.split(separator: "-", omittingEmptySubsequences: false).map { $0.trimmingCharacters(in: .whitespaces) }
        guard bounds.count == 2 else { return nil }
        if bounds[0].isEmpty {
            guard let suffix = Int64(bounds[1]), suffix > 0 else { return nil }
            let start = max(0, totalSize - suffix)
            return (start, totalSize - 1)
        }
        guard let start = Int64(bounds[0]), start >= 0, start < totalSize else { return nil }
        if bounds[1].isEmpty {
            return (start, totalSize - 1)
        }
        guard let rawEnd = Int64(bounds[1]), rawEnd >= start else { return nil }
        return (start, min(rawEnd, totalSize - 1))
    }

    private func readHttpRequestHead(_ fd: Int32) -> String? {
        var collected = Data()
        var buffer = [UInt8](repeating: 0, count: 4096)
        let separator = Data([13, 10, 13, 10]) // \r\n\r\n
        while collected.count < 16_384 {
            let n = Darwin.recv(fd, &buffer, buffer.count, 0)
            if n <= 0 { return nil }
            collected.append(contentsOf: buffer.prefix(n))
            if collected.range(of: separator) != nil {
                return String(data: collected, encoding: .utf8)
            }
        }
        return nil
    }

    private func writeSimpleStatus(_ fd: Int32, status: String, extra: String = "") {
        let text = "HTTP/1.1 \(status)\r\n\(extra)Content-Length: 0\r\nConnection: close\r\n\r\n"
        if let data = text.data(using: .utf8) {
            _ = writeAll(fd, data: data)
        }
    }

    private func writeAll(_ fd: Int32, data: Data) -> Bool {
        data.withUnsafeBytes { raw -> Bool in
            guard let base = raw.baseAddress else { return true }
            var written = 0
            let total = data.count
            while written < total {
                let n = Darwin.send(fd, base.advanced(by: written), total - written, 0)
                if n <= 0 {
                    if errno == EINTR { continue }
                    return false
                }
                written += n
            }
            return true
        }
    }
}

private final class ParallelChunkEntry {
    let index: Int64
    let startOffset: Int64
    let endOffset: Int64
    let expectedLength: Int

    let condition = NSCondition()
    var buffer = Data()
    var complete = false
    var failed = false
    var cancelled = false
    var retries = 0
    weak var task: URLSessionDataTask?

    init(index: Int64, startOffset: Int64, endOffset: Int64) {
        self.index = index
        self.startOffset = startOffset
        self.endOffset = endOffset
        self.expectedLength = Int(endOffset - startOffset + 1)
    }

    func append(_ data: Data) {
        condition.lock()
        if !cancelled {
            buffer.append(data)
        }
        condition.broadcast()
        condition.unlock()
    }

    func markComplete() {
        condition.lock()
        complete = true
        condition.broadcast()
        condition.unlock()
    }

    func markFailed() {
        condition.lock()
        failed = true
        condition.broadcast()
        condition.unlock()
    }

    func cancel() {
        condition.lock()
        cancelled = true
        let activeTask = task
        task = nil
        condition.broadcast()
        condition.unlock()
        activeTask?.cancel()
    }

    func waitForSlice(fromOffset: Int, maxBytes: Int, isStopped: () -> Bool) -> Data? {
        condition.lock()
        defer { condition.unlock() }
        while true {
            if cancelled || isStopped() { return nil }
            let available = buffer.count - fromOffset
            if available > 0 {
                let count = min(available, min(maxBytes, 131_072))
                let range = fromOffset..<(fromOffset + count)
                return buffer.subdata(in: range)
            }
            if complete || failed {
                return nil
            }
            condition.wait(until: Date(timeIntervalSinceNow: 0.25))
        }
    }
}

private final class ParallelChunkManager: NSObject, URLSessionDataDelegate {
    private let upstreamUrl: URL
    private let headers: [String: String]
    private let totalSize: Int64
    private let chunkSize: Int64
    private let connections: Int
    private let maxCachedChunks: Int
    private let totalChunks: Int64

    private let lock = NSLock()
    private var chunks: [Int64: ParallelChunkEntry] = [:]
    private var taskToChunk: [Int: ParallelChunkEntry] = [:]
    private var stopped = false
    private var session: URLSession!

    init(
        upstreamUrl: URL,
        headers: [String: String],
        totalSize: Int64,
        chunkSize: Int64,
        connections: Int,
        maxCachedChunks: Int
    ) {
        self.upstreamUrl = upstreamUrl
        self.headers = headers
        self.totalSize = totalSize
        self.chunkSize = chunkSize
        self.connections = connections
        self.maxCachedChunks = maxCachedChunks
        self.totalChunks = (totalSize + chunkSize - 1) / chunkSize
        super.init()

        let config = URLSessionConfiguration.ephemeral
        config.httpMaximumConnectionsPerHost = max(connections + 2, 8)
        config.timeoutIntervalForRequest = 20
        config.timeoutIntervalForResource = 120
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        let delegateQueue = OperationQueue()
        delegateQueue.maxConcurrentOperationCount = max(connections + 2, 8)
        delegateQueue.qualityOfService = .userInitiated
        self.session = URLSession(configuration: config, delegate: self, delegateQueue: delegateQueue)
    }

    func ensureChunkAndPrefetch(chunkIndex: Int64) -> ParallelChunkEntry {
        lock.lock()
        defer { lock.unlock() }

        let target = getOrStartLocked(chunkIndex: chunkIndex)
        let prefetchEnd = min(totalChunks - 1, chunkIndex + Int64(connections) - 1)
        if chunkIndex + 1 <= prefetchEnd {
            for nextIdx in (chunkIndex + 1)...prefetchEnd {
                _ = getOrStartLocked(chunkIndex: nextIdx)
            }
        }
        evictOutsideWindowLocked(currentChunk: chunkIndex)
        return target
    }

    func stopAll() {
        lock.lock()
        stopped = true
        let allEntries = Array(chunks.values)
        chunks.removeAll()
        taskToChunk.removeAll()
        lock.unlock()

        for entry in allEntries {
            entry.cancel()
        }
        session.invalidateAndCancel()
    }

    private func getOrStartLocked(chunkIndex: Int64) -> ParallelChunkEntry {
        if let existing = chunks[chunkIndex], !existing.failed, !existing.cancelled {
            return existing
        }
        let startOffset = chunkIndex * chunkSize
        let endOffset = min(totalSize - 1, startOffset + chunkSize - 1)
        let entry = ParallelChunkEntry(index: chunkIndex, startOffset: startOffset, endOffset: endOffset)
        chunks[chunkIndex] = entry
        if !stopped {
            startTaskLocked(for: entry)
        } else {
            entry.cancel()
        }
        return entry
    }

    private func startTaskLocked(for entry: ParallelChunkEntry) {
        var request = URLRequest(url: upstreamUrl)
        request.httpMethod = "GET"
        for (key, value) in headers {
            if key.caseInsensitiveCompare("Range") == .orderedSame { continue }
            request.setValue(value, forHTTPHeaderField: key)
        }
        request.setValue("bytes=\(entry.startOffset)-\(entry.endOffset)", forHTTPHeaderField: "Range")
        let task = session.dataTask(with: request)
        entry.task = task
        taskToChunk[task.taskIdentifier] = entry
        task.resume()
    }

    private func evictOutsideWindowLocked(currentChunk: Int64) {
        guard chunks.count > maxCachedChunks else { return }
        let keepMin = max(0, currentChunk - 1)
        let keepMax = currentChunk + Int64(maxCachedChunks) - 1
        var evicted: [ParallelChunkEntry] = []
        for (idx, entry) in chunks {
            if idx < keepMin || idx > keepMax {
                evicted.append(entry)
            }
        }
        for entry in evicted {
            chunks.removeValue(forKey: entry.index)
            if let taskId = entry.task?.taskIdentifier {
                taskToChunk.removeValue(forKey: taskId)
            }
        }
        // Cancel outside dictionary mutation
        for entry in evicted {
            entry.cancel()
        }
    }

    // MARK: - URLSessionDataDelegate

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        if let http = response as? HTTPURLResponse, http.statusCode != 206 && http.statusCode != 200 {
            completionHandler(.cancel)
            return
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.lock()
        let entry = taskToChunk[dataTask.taskIdentifier]
        lock.unlock()
        entry?.append(data)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let entry = taskToChunk.removeValue(forKey: task.taskIdentifier)
        let isStopped = stopped
        if let entry, error != nil, !isStopped, !entry.cancelled, entry.retries < 1, entry.buffer.isEmpty {
            entry.retries += 1
            startTaskLocked(for: entry)
            lock.unlock()
            return
        }
        lock.unlock()

        guard let entry else { return }
        if error != nil || entry.buffer.isEmpty {
            entry.markFailed()
        } else {
            entry.markComplete()
        }
    }
}
