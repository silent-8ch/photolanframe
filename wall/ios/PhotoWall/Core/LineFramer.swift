import Foundation

/// Splits a TCP byte stream into `\n`-terminated lines. Lines longer than `maxLineLength`
/// are dropped whole (the framer skips to the next newline) so a misbehaving peer cannot
/// grow the buffer without bound.
struct LineFramer {
    let maxLineLength: Int
    private var buffer = Data()
    private var discarding = false
    private(set) var droppedLines = 0

    init(maxLineLength: Int = 1 << 20) {
        self.maxLineLength = max(1, maxLineLength)
    }

    var bufferedByteCount: Int { return buffer.count }

    mutating func reset() {
        buffer = Data()
        discarding = false
    }

    /// Feeds bytes; returns every complete, non-empty line (without `\n` / trailing `\r`).
    mutating func append(_ data: Data) -> [Data] {
        var lines: [Data] = []
        var start = data.startIndex
        let end = data.endIndex
        while start < end, let nl = data[start..<end].firstIndex(of: 0x0A) {
            let chunk = data[start..<nl]
            if discarding {
                discarding = false
            } else if buffer.count + chunk.count > maxLineLength {
                droppedLines += 1
            } else {
                buffer.append(chunk)
                if buffer.last == 0x0D {
                    buffer.removeLast()
                }
                if !buffer.isEmpty {
                    lines.append(Data(buffer))
                }
            }
            buffer = Data()
            start = data.index(after: nl)
        }
        if start < end, !discarding {
            let rest = data[start..<end]
            if buffer.count + rest.count > maxLineLength {
                buffer = Data()
                discarding = true
                droppedLines += 1
            } else {
                buffer.append(rest)
            }
        }
        return lines
    }
}
