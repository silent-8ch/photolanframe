# Photo Wall protocol (v1)

Both apps (`wall/android`, `wall/ios`) must implement this identically.

## Roles

- **Host**: one Android phone. Runs the servers, owns and persists all state, and is also a frame
  (it connects to its own server on `127.0.0.1`).
- **Frame**: any Android or iOS device. Displays its slice of the image and can edit the layout.
- Android asks "Host or Frame" on first launch and remembers it. iOS is always a frame.

## Discovery

- Host registers the mDNS/Bonjour service `_photowall._tcp.` (name `Photo Wall`) on the control port.
- Frames browse for `_photowall._tcp.`, resolve, and connect to the first result.
- Fallback: a frame can be given a host IP manually (remembered); it is tried alongside discovery.

## Ports

| Port  | Use                                   |
|-------|---------------------------------------|
| 47801 | Control: TCP, newline-delimited JSON  |
| 47802 | Image: minimal HTTP/1.1, GET only     |

## Control channel

UTF-8, one JSON object per line (`\n`). Unknown `type`s and unknown fields are ignored.
All lengths are millimetres (floating point). World origin is arbitrary; +x right, +y down.

### Frame → Host

| type            | fields                                                                 | effect |
|-----------------|------------------------------------------------------------------------|--------|
| `hello`         | `id`, `name`, `platform` (`android`/`ios`), `widthPx`, `heightPx`, `widthMm`, `heightMm` | Registers / updates the device and marks it online. Sent on connect and again whenever the screen size changes (rotation). |
| `ping`          | optional `t` (sender's own clock, ms)                                  | Host replies `pong`, echoing `t`. |
| `setMode`       | `mode`: `photo` \| `arrange`                                           | Switches every device. |
| `moveDevice`    | `id`, `x`, `y`                                                         | Sets a device's screen top-left in world mm. |
| `setDevice`     | `id`, any of `scale`, `bezelX`, `bezelY`, `rotation`                   | Updates per-device calibration and rotation. |
| `setImage`      | `url`                                                                  | Host downloads and relays the image. |
| `setBrightness` | `value` 0.05–1.0                                                       | Wall-wide screen brightness. |
| `forget`        | `id`                                                                   | Removes an offline device from the layout. |

- `id` is a UUID generated once per install and persisted.
- `widthPx`/`heightPx` are the real pixel size of the drawing surface in the current orientation.
- `widthMm`/`heightMm` are the device's own best estimate of the physical size of that surface.

### Host → Frame

`pong` – reply to `ping`: `{"type":"pong","t":<echoed t, if the ping had one>,"host":<host wall-clock, ms since Unix epoch>}`.
Older hosts send a bare `{"type":"pong"}`; see Wall time.

`error` – `{"type":"error","message":"..."}` (e.g. image download failed). Shown briefly in arrange mode.

`state` – the complete state, sent to a frame right after its `hello` and broadcast to all frames
after every change:

```json
{
  "type": "state",
  "rev": 42,
  "mode": "photo",
  "brightness": 0.6,
  "image": { "rev": 3, "width": 2048, "height": 1365, "port": 47802, "url": "http://..." },
  "devices": [
    { "id": "…", "name": "Jelly-Pro", "platform": "android", "order": 1, "online": true,
      "widthPx": 240, "heightPx": 432, "widthMm": 30.5, "heightMm": 54.9,
      "scale": 1.0, "x": 0.0, "y": 0.0, "bezelX": 3.0, "bezelY": 8.0, "rotation": 0 }
  ]
}
```

`image` is `null` when no image is set. `image.width/height` are the pixel size of the relayed file.

### Host rules

- New device: `order` = lowest unused positive integer; `scale` 1.0; `bezelX` 3, `bezelY` 8; `rotation` 0;
  placed with its outer rect 5 mm to the right of the current world bounds, top aligned to bounds top
  (first device at 0,0).
- A known `id` reconnecting keeps its order, position and calibration; only name/px/mm are refreshed.
- Clamp: `scale` 0.25–4.0, `bezelX`/`bezelY` 0–50, `brightness` 0.05–1.0.
- `rotation` must be exactly 0, 90, 180 or 270 (anything else: ignore that field). A missing
  `rotation` in persisted state or in a `state` message means 0.
- When a `setDevice` changes `rotation` between portrait (0/180) and landscape (90/270), the host
  immediately swaps that device's stored `widthPx`↔`heightPx`, `widthMm`↔`heightMm` and
  `bezelX`↔`bezelY`, and adjusts `x`,`y` so the centre of its screen rect stays where it was. The
  device's following `hello` (sent after it re-orients) then just confirms the new size. A
  0↔180 or 90↔270 change alters nothing but `rotation`.
- A socket silent for 15 s is dropped and its device marked offline (kept in layout).
- State (devices, mode, brightness, image url + file) is persisted and restored on host restart.
  Mode is always restored as `photo`.

### Frame rules

- Send `ping` every 5 s. If nothing is received for 15 s, close and reconnect.
- Reconnect forever with backoff 1, 2, 4, 8, 10, 10… s, re-running discovery each attempt.
- While disconnected keep showing the last known state/image.

## Image relay

- On `setImage` the host downloads the URL (http/https only, 30 s timeout, max 50 MB), decodes it,
  downsamples so the longest side is ≤ 2048 px, re-encodes JPEG quality 90, stores it, bumps
  `image.rev`, and broadcasts state.
- `GET /image/<rev>` on port 47802 returns the JPEG (`Content-Type: image/jpeg`, `Content-Length`,
  `Connection: close`). Any other path or a stale rev → 404.
- Frames fetch `http://<host>:<image.port>/image/<image.rev>` whenever `image.rev` changes and
  cache the file on disk so it survives restarts.

## Rotation

Devices never follow the orientation sensor. Each device forces its screen orientation from its
own `rotation` in the latest state (remembered locally and applied at launch, default 0), so the
whole UI – photo, arrange editor, dialogs – is drawn upright for the way the device is mounted.
`rotation` is how far the device has been physically turned **clockwise** from upright portrait,
as seen by the viewer:

| rotation | Device, as mounted                      | Android `requestedOrientation`       | iOS interface orientation |
|----------|-----------------------------------------|--------------------------------------|---------------------------|
| 0        | upright portrait                        | `SCREEN_ORIENTATION_PORTRAIT`        | `.portrait`               |
| 90       | turned 90° clockwise (top edge → right) | `SCREEN_ORIENTATION_REVERSE_LANDSCAPE` | `.landscapeLeft`        |
| 180      | upside down                             | `SCREEN_ORIENTATION_REVERSE_PORTRAIT`| `.portraitUpsideDown`     |
| 270      | turned 90° counter-clockwise (top → left) | `SCREEN_ORIENTATION_LANDSCAPE`     | `.landscapeRight`         |

Where the OS refuses an orientation (e.g. upside-down on notched iPhones), the app uses the nearest
allowed orientation and rotates its content view to make up the difference.

After re-orienting, the surface size changes and the device re-sends `hello` with the new
`widthPx`/`heightPx`/`widthMm`/`heightMm`; all geometry below works on those reported sizes, so
it needs no rotation term.

## Geometry (must match exactly on both platforms)

For device `d`:

```
w  = d.widthMm  * d.scale          // effective screen size
h  = d.heightMm * d.scale
screen rect = (d.x, d.y, w, h)
outer rect  = (d.x - d.bezelX, d.y - d.bezelY, w + 2*d.bezelX, h + 2*d.bezelY)
```

World bounds `B` = union of the outer rects of **all** devices (online or not).

The image (`iw` × `ih` px) covers `B` (aspect-fill, centred):

```
s        = max(B.w / iw, B.h / ih)            // mm per image pixel
imgLeft  = B.centerX - iw * s / 2
imgTop   = B.centerY - ih * s / 2
```

Device `d` draws the image into its surface (pixels) at:

```
ppm    = d.widthPx / w                        // pixels per mm (use the same value for x and y)
left   = (imgLeft - d.x) * ppm
top    = (imgTop  - d.y) * ppm
width  = iw * s * ppm
height = ih * s * ppm
```

## Behaviour

- **Photo mode**: fullscreen slice of the image on black. Long-press (≥ 800 ms) anywhere sends
  `setMode arrange`.
- **Arrange mode** (every device shows it at once):
  - A map of the whole wall scaled to fit the screen: each device drawn as its screen rect filled
    with its colour, its outer rect outlined, and its order number centred. Offline devices are
    drawn hatched/dimmed. The image is drawn dimmed behind the map in its `B`-covering position.
  - The device's own order number is shown large, and its own rect is highlighted.
  - Drag a device rect to move it: send `moveDevice` throttled to ≤ 10/s while dragging and once on
    release. While dragging, snap the dragged outer rect's edges to other outer rects' edges when
    within 2 mm.
  - Tap a device rect to select it. For the selected device: `scale` −/+ (step 0.01, hold to
    repeat), `bezelX` −/+ and `bezelY` −/+ (step 0.5 mm), `Rotate` (sends `rotation` + 90, wrapping
    270 → 0), and `Forget` if it is offline.
  - Wall controls: `Image URL` (text entry → `setImage`), `Brightness` −/+ (step 0.05), `Done`
    (→ `setMode photo`).
  - Must be usable on a 240×432 px, 2.45" screen.
- Device colours by `order` (1-based, cycling):
  `#E6194B #3CB44B #4363D8 #F58231 #911EB4 #42D4F4 #F032E6 #BFEF45 #FABED4 #469990`
- Always: screen kept awake, fullscreen with system bars hidden, screen brightness set from
  `state.brightness`.

## Wall time (clock sync)

Animations must line up across devices, so every frame estimates the host's clock:

- Each `ping` carries `t` = the frame's monotonic clock in ms. On `pong` at local monotonic time
  `now`: `rtt = now - t`, `offset = host + rtt/2 - localWallClockMs`.
- Keep the last 8 samples and use the `offset` of the one with the smallest `rtt`. Send 3 pings
  200 ms apart right after connecting, then the normal one every 5 s.
- **Wall time** `W = localWallClockMs + offset` (ms, as a double). Before any sample exists, or if
  the host's `pong` has no `host` field, `offset = 0`.

## Deterministic hash

Shared pseudo-random numbers come from this function, computed in unsigned 32-bit arithmetic
(wrap on overflow; `>>>` is a logical shift):

```
hash(i, k):
  u = i * 374761393 + k * 668265263
  u = (u ^ (u >>> 13)) * 1274126177
  u = u ^ (u >>> 16)
  return u / 4294967296.0            // in [0, 1)
```

Test vectors: `hash(0,0) = 0.0`, `hash(1,0) = 0.5081244609318674`, `hash(0,1) = 0.7682745542842895`,
`hash(7,3) = 0.6220613436307758`, `hash(123,5) = 0.08783966512419283`,
`hash(4095,9) = 0.18122751754708588`.

## Idle animation

Shown in photo mode whenever there is no picture to draw (`image` is `null`, or the picture has not
been downloaded yet and none is cached). It replaces any "no image" text. It is drawn in world
millimetres so it flows across devices as one surface.

Six soft blobs, `i = 0..5`, on a black background, with `T = W / 1000` (seconds) and `B` the world
bounds (if the device has no state yet, `B` is its own screen rect at 0,0):

```
P1 = 40 + 50 * hash(i, 2)                       // seconds
P2 = 40 + 50 * hash(i, 3)
cx = B.centerX + 0.5 * B.w * sin(2π * (T / P1 + hash(i, 0)))
cy = B.centerY + 0.5 * B.h * sin(2π * (T / P2 + hash(i, 1)))
R  = 0.45 * max(B.w, B.h)
colour = device palette[i]                      // the first six palette colours, in order
```

Each blob is a radial gradient centred at (`cx`,`cy`): the colour at alpha 0.55 in the centre
fading linearly to alpha 0 at radius `R`. Blobs are composited additively (Android
`PorterDuff.Mode.ADD`, iOS `.plusLighter`). World → device pixels uses the same `ppm` and device
origin as the picture. Redraw at 20–30 frames per second, and only while the idle animation is
actually visible.

# Effects (v2)

Everything below is additive. A frame talking to a host that lacks these fields uses the defaults;
a host ignores messages it does not know. `T = W / 1000` (wall time in seconds) throughout.
`clamp(v, lo, hi)`, `frac(v) = v - floor(v)`.

## State additions

```json
{
  "view":    { "zoom": 1.0, "cx": 0.5, "cy": 0.5 },
  "effects": { "drift": true, "transition": "fade", "overlay": "none", "mood": false, "ball": false, "audience": false },
  "tzOffsetMin": -420,
  "ball":    { "x": 50.0, "y": 40.0, "vx": 0.0, "vy": 0.0, "at": 1796155079788 },
  "image":   { "...": "as before", "at": 1796155081788 }
}
```

- Defaults (also what a frame assumes when a field is missing): `view` 1 / 0.5 / 0.5; `effects` as
  shown above; `tzOffsetMin` 0; `ball` null; `image.at` 0.
- `transition`: `fade` | `wipe` | `none`. `overlay`: `none` | `snow` | `rain` | `fireflies` | `sweep`.
- `tzOffsetMin`: the host's current local-time offset from UTC in minutes.
- `ball` is non-null exactly when `effects.ball` is true.
- `image.at`: host clock (ms) at which frames start the transition to this picture. The host sets
  it to its clock + 2000 when it bumps `image.rev`.
- `view` and `effects` are persisted by the host; `ball` is not.

## New messages

Frame → Host:

| type         | fields                         | effect |
|--------------|--------------------------------|--------|
| `getState`   | –                              | Host replies with `state` to this socket only (works without `hello`). |
| `setView`    | `zoom`, `cx`, `cy`             | Sets the wall view. Host clamps `zoom` 1–8 and `cx`,`cy` 0–1, broadcasts state. |
| `setEffects` | any of the `effects` fields    | Updates those fields (invalid values ignored), broadcasts state. Turning `ball` on places the ball at the centre of `B`, at rest. |
| `ripple`     | `x`, `y` (world mm)            | Host broadcasts a `ripple` event. Max 5 per second per socket; extra ones are dropped. |
| `nav`        | `dir`: `1` or `-1`             | Host broadcasts a `nav` event (next / previous picture). Max 2 per second per socket. |
| `ballMove`   | `x`, `y`                       | Ball held at that point: `ball = {x, y, 0, 0, now}` (clamped into bounds). Ignored if the ball is off. |
| `ballThrow`  | `x`, `y`, `vx`, `vy` (mm/s)    | Ball released: `ball = {x, y, vx, vy, now}`, speed clamped to 1500 mm/s. Ignored if the ball is off. |

Host → every control socket (events, not part of state):

- `{"type":"ripple","x":..,"y":..,"at":<host ms>}`
- `{"type":"nav","dir":1}` – acted on by whatever is feeding pictures (the Mac feed); frames ignore it.

## View, drift and picture placement

This replaces the "image covers `B`" formulas; with the defaults and drift off it gives the same
result.

```
if effects.drift:
  driftZoom = 1.10 + 0.08 * sin(2π * T / 97)
  driftX    = 0.06 * sin(2π * T / 131)
  driftY    = 0.06 * sin(2π * T / 173 + 1.3)
else:
  driftZoom = 1, driftX = 0, driftY = 0

z     = clamp(view.zoom * driftZoom, 1, 8)
s     = max(B.w / iw, B.h / ih) * z            // mm per image pixel
halfW = B.w / (2 * iw * s)                      // half the visible fraction of the picture
halfH = B.h / (2 * ih * s)
cx    = clamp(view.cx + driftX, halfW, 1 - halfW)
cy    = clamp(view.cy + driftY, halfH, 1 - halfH)
imgLeft = B.centerX - cx * iw * s
imgTop  = B.centerY - cy * ih * s
```

Device pixels then follow from `imgLeft`, `imgTop`, `s` exactly as before. Frames ease the `view`
they display toward the state's `view` (`v += (target - v) * (1 - exp(-dt / 0.12 s))`); the device
being touched applies its own gesture immediately.

## Gestures in photo mode

Touch position → world mm: `world = (d.x + px / ppm, d.y + py / ppm)`.

| gesture | action |
|---------|--------|
| Long-press ≥ 800 ms, moved < 3 mm | `setMode arrange` (as before) |
| Tap (< 300 ms, moved < 3 mm) | `ripple` at that point |
| Double tap | `setView` 1 / 0.5 / 0.5 |
| Two-finger pinch / drag | Zoom and pan: the picture point under the gesture centroid stays under it. `setView` at most 15 per second while moving, and once on release. |
| One-finger horizontal swipe: ≥ 15 mm within 600 ms, with \|dx\| > 2\|dy\| | `nav`: swipe left → `dir 1`, swipe right → `dir -1` |
| One-finger drag starting within `max(12 mm, 2 × ball radius)` of the ball (ball on) | `ballMove` at most 15 per second while dragging; on release `ballThrow` with the finger's velocity over the last 100 ms. Takes priority over tap and swipe. |

## Transitions

Frames keep the previous picture (or the idle animation, if there was none) and blend to the new
one. `D = 1500 ms`, `p = clamp((W - start) / D, 0, 1)` where `start = image.at`, or the moment the
new picture finished loading if that is later. Both pictures use the current view.

- `fade`: the new picture is drawn over the old with alpha `p`.
- `wipe`: a soft vertical edge sweeps left → right across the whole wall. `F = 0.15 * B.w`,
  `xe = B.left - F + p * (B.w + F)`; at world x the new picture has alpha
  `clamp((xe - x) / F + 1, 0, 1)`.
- `none`: switch when `W ≥ start`.

## Overlays

Drawn over the picture (and over the idle animation) in world mm. Particle count
`N = clamp(round(B.w * B.h / A), 20, 400)`, particles `i = 0..N-1`.

**snow** (`A = 150`), white circles, alpha 0.8:
```
r = 0.6 + 1.2 * hash(i,0)                       // mm
v = 12 + 18 * hash(i,1)                         // mm/s
a = 4 + 8 * hash(i,2);  q = 3 + 4 * hash(i,3)   // sway mm, sway period s
y = B.top - r + frac(hash(i,4) + T * v / (B.h + 2r)) * (B.h + 2r)
x = B.left + hash(i,5) * B.w + a * sin(2π * (T / q + hash(i,6)))
```

**rain** (`A = 120`), white lines, alpha 0.45, width 0.4 mm, from `(x, y)` to `(x - 0.2*len, y - len)`:
```
len = 6 + 6 * hash(i,0);  v = 250 + 150 * hash(i,1)
y = B.top + frac(hash(i,2) + T * v / (B.h + len)) * (B.h + len)
x = B.left + hash(i,3) * (B.w + 0.2 * len)
```

**fireflies** (`A = 600`), colour `#FFE680`, a 1.2 mm core inside a radial glow fading to 0 at 5 mm:
```
x = B.centerX + 0.5 * B.w * sin(2π * (T / (20 + 40 * hash(i,2)) + hash(i,0)))
y = B.centerY + 0.5 * B.h * sin(2π * (T / (20 + 40 * hash(i,3)) + hash(i,1)))
alpha = 0.15 + 0.85 * (0.5 + 0.5 * sin(2π * (T / (2 + 3 * hash(i,4)) + hash(i,5))))
```

**sweep**: a diagonal band of light crossing the wall every 14 s. With
`a(x,y) = (x - B.left) + 0.5 * (y - B.top)`, `S = B.w + 0.5 * B.h`, `Wd = 0.25 * S`,
`c = -Wd + frac(T / 14) * (S + 2 * Wd)`: white with alpha `0.35 * max(0, 1 - |a - c| / (Wd / 2))`.

## Time-of-day mood

When `effects.mood` is on. Local hour `h = (W / 3600000 + tzOffsetMin / 60) mod 24`.
Night factor `n`: 1 for `h ≥ 22` or `h < 6`; 0 for `8 ≤ h ≤ 18`; linear from 1 to 0 over 6 → 8;
linear from 0 to 1 over 18 → 22.

- A full-screen rect of `#FF8A00` at alpha `0.22 * n` over everything except the arrange UI.
- Screen brightness = `max(0.05, state.brightness * (1 - 0.7 * n))`.

Re-evaluate at least once a minute.

## Ripples

For a `ripple` event: `age = (W - at) / 1000`, life `L = 2.5 s`, `r = 120 * age` mm,
`fade = (1 - age / L)²`. Draw two white rings centred on (`x`,`y`), stroke width 2 mm: radius `r`
at alpha `0.6 * fade`, and radius `r - 8` (if positive) at alpha `0.3 * fade`. Keep at most 8
ripples (drop the oldest); ignore events already older than `L`.

## Ball

Radius 6 mm, colour `#FFD23F` with a lighter highlight. Drag coefficient `k = 0.6 / s`.
For the segment `ball = {x, y, vx, vy, at}` and `τ = max(0, (W - at) / 1000)`:

```
pos(τ) = (x, y) + (vx, vy) * (1 - exp(-k τ)) / k
vel(τ) = (vx, vy) * exp(-k τ)
```

Frames only evaluate `pos`. The host owns the physics. The ball's centre is confined to `B` inset
by the radius. For each axis with non-zero velocity the host finds the wall hit:
`b` = the bound the ball is moving toward, `q = k * (b - p0) / v0`; if `q < 1`, it hits at
`τ = -ln(1 - q) / k`. At the earliest hit the host starts a new segment at `pos(τ)` with `vel(τ)`,
the hit axis multiplied by `-0.85`, `at` = hit time, and broadcasts state. It stops scheduling
bounces once the speed is under 5 mm/s. If `B` changes, the ball is re-clamped into bounds, at rest.

## Draw order and redraw

Photo mode, bottom to top: picture (or idle animation) with transition → ball → overlay →
ripples → mood tint. Frames redraw at 20–30 frames per second only while something is moving
(idle animation, drift, an overlay, a transition, ripples, a moving ball, view easing) and
otherwise only when state changes.

## Arrange mode additions

An `FX` control opens the effect settings: Drift on/off, Transition (fade / wipe / none), Overlay
(none / snow / rain / fireflies / sweep), Mood on/off, Ball on/off, Reset view. Each sends
`setEffects` / `setView`.

## Animated GIFs

- **Host.** On `setImage`, if the downloaded file is a GIF (`GIF87a`/`GIF89a`) with more than one
  frame, and it is ≤ 20 MB, ≤ 2048 px on its longest side, and `width × height × frames` ≤
  60,000,000, the host keeps the original bytes instead of re-encoding: `GET /image/<rev>` serves
  them as `image/gif`, and `state.image` gains `"kind": "gif"` with `width`/`height` from the GIF's
  logical screen. Any other file (including a GIF over those limits or with one frame) is handled as
  before and has `"kind": "still"`. A missing `kind` means `still`.
- **Timeline** (identical on every platform). For frame `j`, `delay_j` = the frame's GIF delay in
  ms (hundredths × 10); a delay under 20 ms counts as 100 ms. `Dg = Σ delay_j`. With
  `t = (W - image.at) mod Dg` (use `t = 0` while `W < image.at`), the frame shown is the one whose
  interval `[start_j, start_j + delay_j)` contains `t`, where `start_j` is the sum of the earlier
  delays. The GIF loops forever regardless of its own loop count.
- **Frames** composite GIF frames correctly (disposal methods, transparency over black) and draw the
  current frame exactly where a still picture of the same size would go; view, drift, transitions,
  overlays and everything else apply unchanged. A GIF counts as "something moving" for the redraw
  rule, but frames only need to redraw when the frame index changes.
- Frames must bound memory: decode lazily or keep a limited cache of decoded frames rather than
  holding every frame of a large GIF at once.

# Motion (v3)

Replaces the `driftZoom`/`driftX`/`driftY` formulas in "View, drift and picture placement" whenever
`effects.drift` is true. With `effects.drift` false, placement is exactly as in v2 with drift off
(no rotation). The idle animation is unchanged.

## Ken Burns path (fresh per picture)

`r = image.rev`, `τ = max(0, (W - image.at) / 1000)` seconds since the picture's start,
`L = 15` seconds per move, `k = floor(τ / L)`, `p = τ / L - k`, `e = p * p * (3 - 2 * p)`.

Pose `k` of picture `r` (hash is the shared deterministic hash; its second argument wraps as uint32):

```
zk(k)  = 1.15 + 0.85 * hash(r, 3k)       // 1.15 … 2.0
cxk(k) = hash(r, 3k + 1)                 // 0 … 1, clamped below
cyk(k) = hash(r, 3k + 2)
```

Current pose: `zp = lerp(zk(k), zk(k+1), e)`, `cxp = lerp(cxk(k), cxk(k+1), e)`,
`cyp = lerp(cyk(k), cyk(k+1), e)`.

## Sway

```
θ = rad( 3.0 * sin(2π * T / 29) + 1.5 * sin(2π * T / 47 + 0.7) )     // degrees → radians
c = cos|θ|, n = sin|θ|
f = c + n * max(B.w, B.h) / min(B.w, B.h)                             // keeps the wall covered
```

## Placement

```
s0    = max(B.w / iw, B.h / ih)
z     = clamp(view.zoom * zp, 1, 8) * f
s     = s0 * z                                        // mm per image pixel
halfW = (B.w * c + B.h * n) / (2 * iw * s)
halfH = (B.w * n + B.h * c) / (2 * ih * s)
cx    = (halfW >= 0.5) ? 0.5 : clamp(cxp + (view.cx - 0.5), halfW, 1 - halfW)
cy    = (halfH >= 0.5) ? 0.5 : clamp(cyp + (view.cy - 0.5), halfH, 1 - halfH)
```

The picture point (`cx * iw`, `cy * ih`) sits at `B`'s centre, the picture is scaled by `s` mm per
image pixel, and it is rotated by `θ` (positive = clockwise as seen by the viewer) about `B`'s
centre. Each device maps world mm to its pixels with the same `ppm` and origin as before, so the
rotation is about the same world point on every device.

## Notes

- During a transition, the outgoing and incoming pictures each use their own `r`/`image.at` path;
  `θ` is shared.
- Pinch/pan gestures change `view` as before; the touched device's anchor maths must use the
  displayed placement including `zp`, `cxp`, `cyp`, `θ` and `f`.
- Motion counts as "something moving" for the redraw rule.

# Streaming (v4)

The host (now the Mac) renders every device's slice itself and streams it as H.264 video. Frames
only decode and present the video. On-device rendering stays as a fallback.

## Roles

- **Stream host** = the desktop host. Phone hosts do not stream; frames connected to a phone host
  keep rendering locally as before.
- The host advertises streaming by adding `"stream": {"port": 47803, "fps": 60}` to `state`.
  No `stream` field → no streaming (render locally).

## What the host renders

For each online device in `state.devices`, exactly what that device would draw in photo mode
under v2/v3 (picture or idle animation, transitions, GIF frame, Motion v3 path and sway, ball,
overlay, ripples, mood tint), in that device's own surface orientation and pixel aspect, using the
same formulas and the host's own clock as wall time. Nothing is rendered for arrange mode.

- Render size: the device's `widthPx × heightPx` scaled down uniformly so the longer side is at
  most 1280 px, then each side rounded down to an even number (minimum 16). The device scales the
  video to fill its surface.
- Frame rate: `stream.fps` (60). Frame `n` represents wall time `T0 + n * 1000 / fps` ms, where
  `T0` is chosen by the host when that device's stream starts.
- Encoding: H.264 Constrained Baseline profile, level ≤ 4.0 (so Android 5.1 and iOS 12 hardware
  decoders accept it), no B-frames, an IDR every 2 s and on stream start, Annex-B byte stream,
  SPS/PPS repeated before every IDR. On macOS use ffmpeg `h264_videotoolbox` (fall back to
  `libx264 -profile:v baseline -tune zerolatency` if unavailable), constant frame rate,
  target 2 Mbps for 1280-class sizes, scaled with pixel count (minimum 300 kbps).

## Stream channel (TCP, port 47803)

1. Device connects and sends one JSON line: `{"type":"streamHello","id":"<device id>"}`.
2. Host replies with one JSON line: `{"type":"streamInfo","width":W,"height":H,"fps":60}`,
   then a sequence of binary packets until the connection closes:

```
uint32 BE  length of payload (bytes)
int64  BE  presentation wall time, ms (host clock)
uint8      flags (bit 0 = keyframe)
payload    one complete access unit, Annex-B (start codes included)
```

- If the device's `widthPx/heightPx` change (rotation), the host closes the stream; the device
  reconnects and gets a new `streamInfo`. Unknown id → host closes the socket.
- If a device's socket cannot keep up (send buffer full), the host drops non-key frames for it
  until the next keyframe rather than queueing.
- One stream connection per device; a new one replaces the old.

## Presenting (sync)

Devices present each frame at its presentation wall time using their v2 wall-time offset, so all
devices show the same moment together:

- **Android:** `MediaCodec` (`video/avc`) decoding to the display `Surface`; release each output
  buffer with `releaseOutputBuffer(index, renderTimeNs)` where `renderTimeNs` is the frame's
  presentation wall time converted to `System.nanoTime()` base (`(pts - W) ms + nanoTime now`).
  Drop frames that are already more than 1 frame late.
- **iOS:** `AVSampleBufferDisplayLayer` with a `controlTimebase` whose time is wall time
  (seconds), rate 1, re-synced from the offset estimate at most once per second only if it
  differs by > 10 ms; each sample's presentation timestamp = its wall time.
- **Latency:** the host renders `D = 250 ms` ahead of its wall time (frame wall time = host now +
  250 ms at render time), so frames arrive before they are due.

## Fallback

The device renders locally (v2/v3) whenever it has no stream, or no frame has been presented for
2 s, and switches back to the stream at the next keyframe. Arrange mode, dialogs and the debug HUD
are always drawn locally on top (the HUD adds: `STREAM` or `LOCAL`, stream fps, dropped frames,
decoder name).

## Input

Unchanged: gestures are recognised on the device and sent on the control channel; the host
applies them and the effect appears in the stream.

## Videos (stream host only)

- `setImage` may point at a video (mp4, mov, m4v, webm — anything the host's ffmpeg/ffprobe reads).
  Only the desktop host accepts videos; a phone host answers `error` "Videos need the Mac host".
- The host probes it (ffprobe: width, height, duration, has audio), stores the file, and sets
  `image` to `{"kind": "video", "rev", "width", "height", "durationMs", "at", ...}`. `width`/
  `height` are the displayed size after rotation metadata.
- `GET /image/<rev>` serves a **poster** JPEG (the frame at 10% of the duration, ≤ 2048 px) so
  frames without a stream show that still in local fallback. Frames treat `kind: "video"` like a
  still for local rendering.
- **Timeline:** the video starts at `image.at` and plays **once**; video time
  `v = clamp(W - image.at, 0, durationMs)`. After it ends, its last frame stays until the next
  picture. Motion v3, transitions, overlays etc. apply to video frames exactly as to a still of
  that size.
- **Rendering:** the host decodes the video once with ffmpeg into frames at its own frame rate
  (scaled to ≤ 1280 px longest side), and every device renderer samples the frame at `v`.
- **Audio:** if the video has audio, the Mac plays it through its default output, starting so that
  audio time 0 is heard at wall time `image.at` (start it at `image.at` with the same `D`-free host
  clock; use ffmpeg/ffplay or AVFoundation via a small helper — no new libraries in the JVM).
  It stops when the picture changes. A host option `--no-audio` disables it.
- The Mac feed plays a video once: it waits `durationMs + 2000` (from the `state`) before the next
  slideshow step instead of its normal interval.

## Audio controls (desktop host)

- State gains `"audio": {"enabled": true, "volume": 0.8}` (desktop host only; missing → no audio
  controls). Persisted by the host. `--no-audio` forces `enabled` false.
- New control message `setAudio` with any of `enabled` (bool) and `volume` (0.0–1.0, clamped).
  The host applies it at once: muting stops playback; unmuting or changing volume during a video
  restarts playback at the current video position (`v`) with the new volume, keeping it in sync
  with the wall. Broadcast state afterwards.

## Video seeking (desktop host)

- New control message `seekVideo` with `positionMs` (clamped to 0…`durationMs`). Ignored unless
  the current image is a video.
- The host sets `image.at = hostNow + 250 - positionMs` (the 250 ms stream lead, so the jump is
  seen without a backwards glitch), restarts audio at `positionMs` if audio is on, and broadcasts
  state. Everything timed from `image.at` (video frame, Motion v3 path) follows. This is not a new
  picture: `image.rev` is unchanged and no transition runs.
- Anyone feeding pictures must compute "video finished" from the latest `image.at`:
  it ends at `image.at + durationMs`.

## Screen sharing (desktop host)

- The desktop host can show a live region of one of the Mac's screens instead of the picture.
- State gains `"screen": {"active": false, "display": 0, "x": 0, "y": 0, "w": 1280, "h": 720,
  "fps": 30}` (desktop host only; persisted except `active`, which always restores as false).
  `display` indexes the Mac's screens in ffmpeg avfoundation order ("Capture screen N");
  `x, y, w, h` are in that screen's pixels.
- New control message `setScreen` with any of those fields. Clamp the rectangle to the display,
  minimum 64×64; `fps` 5–60.
- While `active`: the host captures that region with ffmpeg avfoundation (`-capture_cursor 1`),
  and in every device's render it replaces the picture with the latest captured frame placed by
  the v2 cover formulas with drift off and the default view (no Motion v3, no sway, no gestures'
  view changes, no overlays, no ripples, no ball, no mood tint) — still, level and sharp. The
  slideshow should not change the picture while sharing (the Mac feed pauses its timer).
- `state.image` is unchanged while sharing; when `active` goes false everything resumes as before.
- Frames without a stream show their normal local rendering (screen sharing is stream-only).
- If capture fails (e.g. macOS Screen Recording permission not granted) the host sends `error`
  with a message naming the permission and sets `active` false.
- The host provides `GET /screen/<display>.jpg` on the image port: a current screenshot of that
  display scaled to ≤ 1600 px wide, for the region picker. Also a list of displays with their pixel
  sizes in state: `"displays": [{"index": 0, "w": 3440, "h": 1440, "name": "..."}]`.

## Adaptive stream quality

- Every second a streaming device sends on its **stream** socket (device → host, one JSON line,
  the only data a device ever sends after `streamHello`):
  `{"type":"streamStats","shown":N,"late":N,"dropped":N,"queue":N}` — counts for the last second.
- The host keeps a quality level per device id (remembered while the host runs):

| level | fps | size cap (longer side) |
|-------|-----|------------------------|
| 0     | 60  | 1280                   |
| 1     | 30  | 1280                   |
| 2     | 30  | 960                    |
| 3     | 30  | 720                    |
| 4     | 20  | 540                    |

- Step down one level when, in 3 consecutive reports, `late + dropped > 10%` of the frames the
  level sends per second. Step up one level after 60 s in a row with `late + dropped == 0` at the
  current level; after a step up, if it has to step down again within 60 s, don't try stepping up
  again for 10 minutes.
- A level change restarts that device's stream: the host closes the socket; the device reconnects
  and gets a new `streamInfo` (with the new `width`, `height`, `fps`). Frame wall times stay on the
  same clock, so sync is unaffected.
- The HUD shows the level (`Q0`…`Q4`). The host log's stream stats line shows it too.

## Device stats

- Every 10 s each device sends on the control channel:
  `{"type":"deviceStats","battery":0.0–1.0 or null,"charging":true|false|null,
    "tempC":number or null,"thermal":"nominal"|"fair"|"serious"|"critical"|null,
    "fps":local render fps or null,"mode":"STREAM"|"LOCAL","uptimeS":seconds since app start}`
  - Android: battery level/plugged/temperature from the sticky `ACTION_BATTERY_CHANGED` intent
    (`temperature` is tenths of °C); `thermal` null below API 29, else from
    `PowerManager.getCurrentThermalStatus()` mapped none/light→nominal, moderate→fair,
    severe→serious, critical/emergency/shutdown→critical.
  - iOS: `UIDevice.batteryLevel` (enable monitoring; −1 → null), `batteryState` charging/full →
    true; `tempC` null; `thermal` from `ProcessInfo.thermalState`.
- The host keeps the latest stats per device (not persisted) and adds them to each device entry
  in `state` as `"stats": {…, "at": host ms received}`, merged with its own per-device stream
  numbers: `"stream": {"level": n, "fps": encode fps, "shown": last reported shown/s,
  "late": n, "dropped": n}` (null when not streaming). The host does not rebroadcast state just
  because stats arrived; stats ride along with the next state broadcast, and `getState` always
  returns the latest.

## Camera sensing

Every frame watches the room with its front camera while `state.cameras` is true, and reports the
faces it sees. Only numbers leave the phone: never pictures.

### Turning the cameras on and off

- `state.cameras` (boolean, top-level in `state`, **default false**; a frame treats a missing field
  as false). Persisted by the host with the rest of the state.
- Frame → host: `{"type":"setCameras","on":true|false}`. Non-boolean `on` is ignored. The host
  updates `state.cameras` and broadcasts `state` if it changed. Works without `hello`.
- While `cameras` is false a frame releases its camera entirely (no capture, no detection, the OS
  camera indicator goes out) and instead sends `{"type":"sense","status":"off"}` (faces empty,
  `hfov`/`vfov` null) once right away and then every 5 s. When it becomes true the frame starts
  the camera again (asking for permission only if it has never asked) and reports as below.
- The camera is only started once the frame has received a `state` with `cameras: true`; a frame
  that has not heard from the host keeps it off.

### Frame → host

About 5 times a second (at most one per 200 ms), on the control channel, after `hello`:

```json
{"type":"sense","status":"ok","hfov":62.0,"vfov":48.0,
 "faces":[{"x":0.41,"y":0.30,"w":0.12,"h":0.16,"ax":-3.6,"ay":-7.9,"aw":7.6,"yaw":12.0,"roll":-2.0}]}
```

- `status`: `ok` | `noPermission` (camera permission refused) | `noCamera` (no front camera) |
  `error` (camera or detector failed) | `off` (`state.cameras` is false). Anything but `ok` has `faces` empty and `hfov`/`vfov` null.
  A frame whose camera is not `ok` still sends one `sense` every 5 s so the page can show why.
- Axes are the device's **interface axes as mounted**: `+x` toward the right of the upright UI as
  the viewer sees it, `+y` toward its bottom (the same axes as the device's screen rect in world
  mm, so no rotation term is needed). The frame converts the camera image into these axes,
  including the front camera's mirroring: a person who steps to the viewer's right moves toward `+x`.
- `hfov`, `vfov`: the camera's field of view in degrees along `+x` and `+y` for the analysed image.
- Per face (at most 8, largest first): `x`,`y`,`w`,`h` the box, normalised 0–1 in those axes;
  `ax`,`ay` the angle in degrees from the camera's axis to the box centre, positive toward `+x`/`+y`:
  `ax = atan((x + w/2 − 0.5) · 2 · tan(hfov/2))`, `ay` the same with `y`, `h`, `vfov`;
  `aw` the face's angular width: `aw = 2 · atan(w · tan(hfov/2))`;
  `yaw`, `roll` head angles in degrees from the detector, or null when it gives none.
- The detector: Android ML Kit face detection, iOS Vision face rectangles.

### Host

| type         | from        | effect |
|--------------|-------------|--------|
| `sense`      | a device (after `hello`) | Validated and forwarded to watching sockets as below. Max 8 per second per socket; extra ones are dropped. Not part of `state`, not persisted. Ignored before `hello`. |
| `setCameras` | any socket  | `{"type":"setCameras","on":<bool>}`: sets `state.cameras` (see above). |
| `watchSense` | any socket  | `{"type":"watchSense","on":true}` starts forwarding every device's `sense` to this socket; `false` stops it. Works without `hello`. |

Forwarded (host → watching sockets only):

```json
{"type":"sense","id":"<device id>","at":<host ms received>,"status":"ok","hfov":62.0,"vfov":48.0,"faces":[...]}
```

Validation: unknown `status` → `error`; `hfov`/`vfov` kept only in 1–179 (else null); faces beyond 8
dropped; a face without finite `x`,`y`,`w`,`h` is dropped; `x`,`y` clamped 0–1, `w`,`h` 0–1;
`ax`,`ay` clamped ±90; `aw` 0–180; `yaw`,`roll` clamped ±180 or null.

### Where each camera is (for the page)

In world mm, the camera of device `d` (screen rect `(d.x, d.y, w, h)` as in Geometry) is assumed to
sit in the middle of the bezel along the device's natural top edge:

| rotation | camera point                                  |
|----------|-----------------------------------------------|
| 0        | `(d.x + w/2,           d.y − d.bezelY/2)`     |
| 90       | `(d.x + w + d.bezelX/2, d.y + h/2)`           |
| 180      | `(d.x + w/2,           d.y + h + d.bezelY/2)` |
| 270      | `(d.x − d.bezelX/2,    d.y + h/2)`            |

A face's ray leaves that point in direction `(tan ax, tan ay, 1)` (world x, world y, out of the wall
into the room). With rays from two or more devices the person is the point closest to all of them
(least squares); with one ray the distance along it is `75 mm / tan(aw/2)` (a face ~150 mm wide).

### Audience (desktop host)

- `effects.audience` (boolean, default false; set with `setEffects`, persisted with the other effects).
  Frames that render locally ignore it and keep showing the picture.
- While on, the stream host draws a cartoon audience instead of the picture (overlays, ripples and
  the mood tint still apply): each device's screen rect is split into roughly square cells, one face
  per cell, its look fixed by the device's `order` and the cell index.
- The host locates the person exactly as above (largest face per fresh `ok` camera, least squares,
  single-ray fallback), eases the position with a 0.15 s time constant and faces turn toward / away
  from them with a 0.4 s time constant. Each eye's pupil moves toward the person by the sine of the
  angle between straight out of the wall and the line from that eye to them; with nobody in view the
  faces look around slowly. Every face blinks every 4–7 s.


## Tilt and calibration

The wall may lean back (e.g. standing on a table). Everything above stays in the wall's own frame
(x right, y down the wall, z out of the wall into the room); tilt and calibration only refine it.

### Gravity (tilt)

- `sense` gains `"gravity": [gx, gy, gz]`: the accelerometer's gravity in m/s² in the device's
  interface axes as mounted (`+x` right, `+y` down the screen, `+z` out of the screen toward the
  viewer), averaged over the last ~0.5 s; null when unavailable. It points toward the ground: a
  device standing upright gives about `[0, 9.8, 0]`; one leaning back by θ gives about
  `[0, 9.8·cos θ, −9.8·sin θ]`.
  - Android: `Sensor.TYPE_GRAVITY` if present, else low-passed `TYPE_ACCELEROMETER`. Android's
    sensor axes are the natural portrait axes with `+y` toward the top and `+z` out of the screen,
    and report the reaction (pointing up): negate, flip `y`, then rotate by `rotation` into the
    interface axes.
  - iOS: `CMMotionManager.gravity` (in g, ×9.81; its axes have `+y` toward the top and `+z` out of
    the screen, and gravity already points down): flip `y`, then rotate into the interface axes.
- The host validates it (three finite numbers with length 2–20, else null), forwards it with the
  rest of `sense`, and works out the wall's **down** direction: the unit average of the fresh
  (≤ 2 s) gravity vectors of all devices. Its tilt (degrees leaning back) is
  `atan2(−down.z, down.y)`. State gains `"tilt": {"down": [x, y, z], "deg": 12.3}` or null when no
  device reports gravity; it rides along with the next state like device stats (no extra broadcast).

### Camera calibration

Corrections per camera, learnt by a guided capture on the Mac page and persisted by the host:

```json
"calibration": {
  "faceScale": 1.06,
  "cameras": { "<device id>": { "a": 0.97, "b": 0.012, "dy": -1.8 } },
  "at": 1796155079788
}
```

- Applied to every face before locating the person: `tan(ax') = a · tan(ax) + b`,
  `ay' = ay + dy`; the single-ray distance is multiplied by `faceScale`. A camera without an entry
  uses `a = 1, b = 0, dy = 0`; no calibration means `faceScale = 1`. The host and the Mac page apply
  the same corrections (the page reads `calibration` from `state`).
- Capture (any socket, usually the Mac feed):
  - `{"type":"calibrate","step":"centre"|"left"|"right","distanceMm":1500}`: the person stands
    `distanceMm` straight out from the wall (500–6000), with their face level with the wall's centre
    (`centre`), lined up with the wall's left outer edge (`left`), or its right edge (`right`). The
    host collects the largest face of every fresh `ok` camera for the next 2 s and averages per camera.
    The true point is `P = (B.centerX, ·, distanceMm)` for `centre`, `B.left` / `B.right` for the
    others; `y` is unknown. It replies to that socket
    `{"type":"calibration","step":"centre","cameras":N,"samples":M}` (N cameras that saw a face) or
    `{"type":"calibration","step":"centre","error":"no camera saw a face"}`. A step captured again
    replaces the earlier capture.
  - `{"type":"calibrate","action":"finish"}`: fits and stores the corrections from the captured
    steps, persists, broadcasts state; replies `{"type":"calibration","done":true}` or
    `{"type":"calibration","error":"..."}` (needs `centre`).
    - Per camera, over the captured steps it saw: the true horizontal angle
      `tx = atan((P.x − cam.x) / P.z)`; fit `tan(tx) = a · tan(ax) + b` by least squares (with only
      one step: `a = 1`, `b = tan(tx) − tan(ax)`); keep `a` in 0.5–2 and `b` in ±0.5.
    - `dy`: from the `centre` step, the person's `y` is the average over cameras of
      `cam.y + P.z · tan(ay)`; each camera's `dy = atan((y − cam.y) / P.z) − ay` (degrees, ±20).
    - `faceScale`: the average over all captures of true distance (camera to `P` with that `y`) ÷
      `75 / tan(aw/2)`; kept in 0.5–2.
  - `{"type":"calibrate","action":"reset"}`: removes the calibration, persists, broadcasts state.
  - Captures in progress are discarded when the host restarts; calibration is in `state` (null when
    none) and persisted.

## 3D window (desktop host)

- `effects.window` (boolean, default false; persisted). While on, the stream host draws a 3D scene
  seen through the wall as if it were a window, instead of the picture or the audience (`window`
  wins over `audience`). Overlays, ripples and the mood tint still apply. Frames that render locally
  ignore it.
- Eye point `E`: the located person (calibrated), eased as for the audience; with nobody in view a
  default eye 1.5 m out from the wall's centre that drifts slowly, so the scene still has depth.
- Off-axis projection onto the wall plane `z = 0`: a scene point `Q` (wall frame, `Q.z < E.z`) is
  drawn at `E + (Q − E) · E.z / (E.z − Q.z)` (its x, y in world mm), then into each device's pixels as
  everywhere else. Polygons are filled back to front (painter's order by distance from `E`).
- The scene is aligned with **down** (tilt), so its floor is level in the real room: a room the
  size of `B` going back into the wall (depth 1.5 × `B.width`) with glowing grid lines on its floor,
  ceiling, sides and back; targets and cubes floating at different depths, a few in front of the
  wall (z up to 0.4 × E.z).

# Web frame (desktop host)

For devices too old for the apps (a first-generation iPad on iOS 5): a browser page that shows its
slice as JPEGs rendered by the desktop host. Needs streaming (ffmpeg) on; off with `--no-web`.

- **Port** 47804 (`--web-port`), minimal HTTP/1.1, GET only, `Connection: close`.
- `GET /` – the page (plain ES3 JavaScript). Open it in Safari and use *Add to Home Screen* for
  full screen.
- `GET /hello?id=&name=&w=&h=&wmm=&hmm=` – registers the browser: the host opens a control
  connection to itself for it and sends `hello` with `platform: "web"`. `w`/`h` are device pixels
  (16–8192), `wmm`/`hmm` its size in mm (10–5000), from 132 CSS px per inch. Sent again on rotation.
  `id` is `[A-Za-z0-9-]{1,64}`, kept in `localStorage`. 503 if the host cannot be reached or 8
  browsers are already connected.
- `GET /frame.jpg?id=` – that device's slice right now (same renderer as the stream, longest side
  at most 1280 px); a label in arrange mode or before the device is known. The page asks for the
  next frame when the last one has loaded, at most 10 per second.
- `GET /nav?id=&dir=1|-1` – a swipe (≥ 15 mm within 600 ms, |dx| > 2|dy|): left → `1`, right → `-1`.
- A browser that asks for nothing for 10 s is dropped and its device goes offline. Live sessions
  are kept alive with `ping` every 5 s.
