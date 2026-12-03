import Foundation

/// Edge snapping for dragging a device in the arrange map.
enum Snapping {
    static let threshold = 2.0

    /// The smallest correction (by magnitude) that moves one of `edges` exactly onto one of
    /// `targets`, if any pair is within `threshold`. Zero otherwise.
    static func axisDelta(edges: [Double], targets: [Double], threshold: Double) -> Double {
        var best: Double?
        for e in edges {
            for t in targets {
                let d = t - e
                guard d.isFinite, abs(d) <= threshold else { continue }
                if best == nil || abs(d) < abs(best!) {
                    best = d
                }
            }
        }
        return best ?? 0
    }

    /// Offsets to apply to `outer` so its edges land on nearby edges of `others`.
    static func snap(_ outer: MMRect, to others: [MMRect], threshold: Double = Snapping.threshold) -> (dx: Double, dy: Double) {
        var xs: [Double] = []
        var ys: [Double] = []
        for o in others where o.isFinite {
            xs.append(o.x)
            xs.append(o.maxX)
            ys.append(o.y)
            ys.append(o.maxY)
        }
        let dx = axisDelta(edges: [outer.x, outer.maxX], targets: xs, threshold: threshold)
        let dy = axisDelta(edges: [outer.y, outer.maxY], targets: ys, threshold: threshold)
        return (dx, dy)
    }

    /// Final screen top-left for `device` proposed at (`x`, `y`), snapped against `others`.
    static func snappedPosition(device: WallDevice, x: Double, y: Double, others: [WallDevice],
                                threshold: Double = Snapping.threshold) -> (x: Double, y: Double) {
        var moved = device
        moved.x = x
        moved.y = y
        let outer = Geometry.outerRect(moved)
        guard outer.isFinite else { return (x, y) }
        let delta = snap(outer, to: others.filter { $0.id != device.id }.map(Geometry.outerRect), threshold: threshold)
        return (x + delta.dx, y + delta.dy)
    }
}
