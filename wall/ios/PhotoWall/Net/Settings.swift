import Foundation

/// Small persisted values (UserDefaults).
enum Settings {
    private static let deviceIdKey = "deviceId"
    private static let manualHostKey = "manualHost"
    private static let lastStateKey = "lastStateLine"
    private static let rotationKey = "rotation"
    private static let maxPersistedStateBytes = 256 * 1024

    private static var defaults: UserDefaults { return .standard }

    /// UUID generated once per install.
    static var deviceId: String {
        if let existing = defaults.string(forKey: deviceIdKey), !existing.isEmpty {
            return existing
        }
        let fresh = UUID().uuidString.lowercased()
        defaults.set(fresh, forKey: deviceIdKey)
        return fresh
    }

    static var manualHost: String? {
        get { return HostAddress.normalize(defaults.string(forKey: manualHostKey)) }
        set {
            if let v = HostAddress.normalize(newValue) {
                defaults.set(v, forKey: manualHostKey)
            } else {
                defaults.removeObject(forKey: manualHostKey)
            }
        }
    }

    /// This device's own `rotation` from the last state; applied at launch before connecting.
    static var rotation: Int {
        get { return Rotation.normalize(defaults.integer(forKey: rotationKey)) }
        set { defaults.set(Rotation.normalize(newValue), forKey: rotationKey) }
    }

    /// Local-only debug HUD (FX panel switch); not synced.
    static var debugHUD: Bool {
        get { return defaults.bool(forKey: "debugHUD") }
        set { defaults.set(newValue, forKey: "debugHUD") }
    }

    /// The raw JSON line of the last `state` received, so it survives relaunch.
    static var lastStateLine: Data? {
        get { return defaults.data(forKey: lastStateKey) }
        set {
            if let v = newValue, v.count <= maxPersistedStateBytes {
                defaults.set(v, forKey: lastStateKey)
            } else if newValue == nil {
                defaults.removeObject(forKey: lastStateKey)
            }
        }
    }
}
