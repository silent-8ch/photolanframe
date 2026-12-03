import Foundation

/// Browses for `_photowall._tcp.` and reports each resolved host as (address, port).
final class HostDiscovery: NSObject, NetServiceBrowserDelegate, NetServiceDelegate {
    var onResolved: ((_ host: String, _ port: Int) -> Void)?

    private var browser: NetServiceBrowser?
    private var services: [NetService] = []

    func start() {
        stop()
        let b = NetServiceBrowser()
        b.delegate = self
        browser = b
        b.searchForServices(ofType: WallProtocol.serviceType, inDomain: "local.")
    }

    func stop() {
        browser?.delegate = nil
        browser?.stop()
        browser = nil
        for s in services {
            s.delegate = nil
            s.stop()
        }
        services.removeAll()
    }

    deinit {
        stop()
    }

    // MARK: NetServiceBrowserDelegate

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        guard services.count < 16 else { return }
        service.delegate = self
        services.append(service)
        service.resolve(withTimeout: 5)
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        if let i = services.firstIndex(of: service) {
            services[i].delegate = nil
            services[i].stop()
            services.remove(at: i)
        }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        // The owner retries discovery on every reconnect attempt.
    }

    // MARK: NetServiceDelegate

    func netServiceDidResolveAddress(_ sender: NetService) {
        let port = sender.port
        guard (1...65535).contains(port) else { return }
        let addresses = (sender.addresses ?? []).compactMap(HostDiscovery.numericHost)
        // Prefer a routable IPv4 address: a 169.254.x.x link-local one is often the USB link to
        // the Mac, which drops whenever the cable or the Mac's USB networking blinks.
        if let v4 = addresses.first(where: { $0.isIPv4 && !$0.host.hasPrefix("169.254.") }) {
            onResolved?(v4.host, port)
        } else if let v4 = addresses.first(where: { $0.isIPv4 }) {
            onResolved?(v4.host, port)
        } else if let any = addresses.first {
            onResolved?(any.host, port)
        } else if let name = sender.hostName, !name.isEmpty {
            onResolved?(name, port)
        }
    }

    func netService(_ sender: NetService, didNotResolve errorDict: [String: NSNumber]) {
        // Ignored; the next attempt browses again.
    }

    /// Turns a `sockaddr` blob into a numeric host string.
    static func numericHost(from address: Data) -> (host: String, isIPv4: Bool)? {
        guard address.count >= MemoryLayout<sockaddr>.size else { return nil }
        var buffer = [CChar](repeating: 0, count: Int(NI_MAXHOST))
        var family: sa_family_t = 0
        let result: Int32 = address.withUnsafeBytes { (raw: UnsafeRawBufferPointer) -> Int32 in
            guard let base = raw.baseAddress else { return -1 }
            let sa = base.assumingMemoryBound(to: sockaddr.self)
            family = sa.pointee.sa_family
            return getnameinfo(sa, socklen_t(address.count), &buffer, socklen_t(buffer.count), nil, 0, NI_NUMERICHOST)
        }
        guard result == 0, family == sa_family_t(AF_INET) || family == sa_family_t(AF_INET6) else { return nil }
        let host = String(cString: buffer)
        return host.isEmpty ? nil : (host, family == sa_family_t(AF_INET))
    }
}
