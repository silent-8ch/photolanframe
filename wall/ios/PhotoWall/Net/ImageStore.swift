import UIKit
import ImageIO

/// Fetches the relayed picture from the host, keeps one copy on disk and one decoded in memory.
/// For `kind: gif` the file is the original GIF and `gif` gives access to its frames.
/// All public API and all state are main-thread only.
final class ImageStore {
    static let maxPixelSize = 2048
    static let maxFileBytes: Int64 = 50 * 1024 * 1024
    private static let cacheKeyDefault = "imageKey"
    private static let retryDelay: TimeInterval = 5

    var onChange: (() -> Void)?
    /// The decoded picture (for a GIF: its first frame).
    private(set) var image: UIImage?
    /// Non-nil when the loaded picture is an animated GIF.
    private(set) var gif: GIFSource?
    /// What `image` is: the state's description of it at the time it was requested.
    private(set) var loadedInfo: WallImage?
    private(set) var loadedKey: String?

    private var loadingKey: String?
    private var generation = 0
    private var task: URLSessionTask?
    private var retryTimer: Timer?
    private var wanted: WallImage?
    private var host: String?

    private let directory: URL
    private let fileURL: URL
    private let session: URLSession
    private let work = DispatchQueue(label: "p4u1.dd.photowall.image", qos: .userInitiated)

    init() {
        let fm = FileManager.default
        let base = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        directory = base.appendingPathComponent("PhotoWall", isDirectory: true)
        fileURL = directory.appendingPathComponent("image.jpg")
        try? fm.createDirectory(at: directory, withIntermediateDirectories: true, attributes: nil)
        if let names = try? fm.contentsOfDirectory(atPath: directory.path) {
            for name in names where name.hasPrefix("incoming-") {
                try? fm.removeItem(at: directory.appendingPathComponent(name))
            }
        }
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 30
        config.timeoutIntervalForResource = 120
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.httpMaximumConnectionsPerHost = 1
        session = URLSession(configuration: config)
    }

    deinit {
        retryTimer?.invalidate()
        session.invalidateAndCancel()
    }

    static func key(for info: WallImage) -> String {
        return "\(info.rev)|\(info.width)x\(info.height)|\(info.isGif ? "gif" : "still")|\(info.url)"
    }

    /// Call whenever the state or the connection changes. `host` is nil while disconnected.
    func sync(image info: WallImage?, host: String?) {
        wanted = info
        self.host = host
        guard let info = info else {
            cancelWork()
            let hadSomething = image != nil || loadedKey != nil
            image = nil
            gif = nil
            loadedInfo = nil
            loadedKey = nil
            UserDefaults.standard.removeObject(forKey: ImageStore.cacheKeyDefault)
            try? FileManager.default.removeItem(at: fileURL)
            if hadSomething { onChange?() }
            return
        }
        let key = ImageStore.key(for: info)
        if loadedKey == key || loadingKey == key { return }
        cancelWork()

        if UserDefaults.standard.string(forKey: ImageStore.cacheKeyDefault) == key,
           FileManager.default.fileExists(atPath: fileURL.path) {
            loadFromDisk(key: key, info: info, afterDownload: false)
        } else if let host = host, let url = WallProtocol.imageURL(host: host, port: info.port, rev: info.rev) {
            download(url, key: key, info: info)
        }
    }

    // MARK: Work

    private func cancelWork() {
        generation += 1
        loadingKey = nil
        task?.cancel()
        task = nil
        retryTimer?.invalidate()
        retryTimer = nil
    }

    private func loadFromDisk(key: String, info: WallImage, afterDownload: Bool) {
        loadingKey = key
        let gen = generation
        let url = fileURL
        // GIF frames never need more pixels than the screen's longest side.
        let screenPixels = Int(max(UIScreen.main.nativeBounds.width, UIScreen.main.nativeBounds.height))
        work.async { [weak self] in
            var decoded: UIImage?
            var gif: GIFSource?
            if info.isGif, let g = GIFSource(url: url, maxPixelSize: screenPixels), let first = g.decodeNow(0) {
                gif = g
                decoded = UIImage(cgImage: first, scale: 1, orientation: .up)
            } else {
                decoded = ImageStore.decode(url)
            }
            DispatchQueue.main.async {
                guard let self = self, gen == self.generation else { return }
                self.loadingKey = nil
                if let decoded = decoded {
                    self.image = decoded
                    self.gif = gif
                    self.loadedInfo = info
                    self.loadedKey = key
                    self.onChange?()
                } else {
                    // Unreadable file: forget it. From the cache, go straight to the network;
                    // after a download, wait a little before asking again.
                    UserDefaults.standard.removeObject(forKey: ImageStore.cacheKeyDefault)
                    try? FileManager.default.removeItem(at: url)
                    if afterDownload {
                        self.scheduleRetry()
                    } else {
                        self.sync(image: self.wanted, host: self.host)
                    }
                }
            }
        }
    }

    private func download(_ url: URL, key: String, info: WallImage) {
        loadingKey = key
        let gen = generation
        let staging = directory.appendingPathComponent("incoming-\(gen).jpg")
        let t = session.downloadTask(with: url) { [weak self] temp, response, error in
            var staged = false
            if error == nil, let temp = temp, (response as? HTTPURLResponse)?.statusCode == 200 {
                let fm = FileManager.default
                let size = ((try? fm.attributesOfItem(atPath: temp.path))?[.size] as? NSNumber)?.int64Value ?? 0
                if size > 0, size <= ImageStore.maxFileBytes {
                    try? fm.removeItem(at: staging)
                    staged = (try? fm.moveItem(at: temp, to: staging)) != nil
                }
            }
            DispatchQueue.main.async {
                guard let self = self else { return }
                guard gen == self.generation else {
                    try? FileManager.default.removeItem(at: staging)
                    return
                }
                self.task = nil
                self.loadingKey = nil
                let fm = FileManager.default
                if staged {
                    try? fm.removeItem(at: self.fileURL)
                    if (try? fm.moveItem(at: staging, to: self.fileURL)) != nil {
                        UserDefaults.standard.set(key, forKey: ImageStore.cacheKeyDefault)
                        self.loadFromDisk(key: key, info: info, afterDownload: true)
                        return
                    }
                }
                try? fm.removeItem(at: staging)
                self.scheduleRetry()
            }
        }
        task = t
        t.resume()
    }

    private func scheduleRetry() {
        retryTimer?.invalidate()
        retryTimer = Timer.scheduledTimer(withTimeInterval: ImageStore.retryDelay, repeats: false) { [weak self] _ in
            guard let self = self else { return }
            self.retryTimer = nil
            self.sync(image: self.wanted, host: self.host)
        }
    }

    /// Decodes at most `maxPixelSize` on the longest side, fully, off the main thread.
    static func decode(_ url: URL) -> UIImage? {
        let sourceOptions: [CFString: Any] = [kCGImageSourceShouldCache: false]
        guard let source = CGImageSourceCreateWithURL(url as CFURL, sourceOptions as CFDictionary) else { return nil }
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: maxPixelSize
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary),
              cg.width > 0, cg.height > 0 else { return nil }
        return UIImage(cgImage: cg, scale: 1, orientation: .up)
    }
}
