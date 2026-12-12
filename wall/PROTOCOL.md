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
  "effects": { "drift": true, "transition": "fade", "overlay": "none", "mood": false, "ball": false, "clock": false },
  "tzOffsetMin": -420,
  "ball":    { "x": 50.0, "y": 40.0, "vx": 0.0, "vy": 0.0, "at": 1796155079788 },
  "image":   { "...": "as before", "at": 1796155081788 }
}
```

- Defaults (also what a frame assumes when a field is missing): `view` 1 / 0.5 / 0.5; `effects` as
  shown above; `tzOffsetMin` 0; `ball` null; `image.at` 0.
- `transition`: `fade` | `wipe` | `wipe-left` | `wipe-down` | `wipe-up` | `slide` | `zoom` | `circle` | `random` | `none`. `overlay`: `none` | `snow` | `rain` | `fireflies` | `sweep`.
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

The stream host draws more (a frame rendering locally shows `fade` for any of these). With
`e = p² (3 − 2p)`:

- `wipe-left`, `wipe-down`, `wipe-up`: the `wipe` edge travelling right → left, top → bottom and
  bottom → top. Along an axis of length `L` starting at `a`, `F = 0.15 L`; the edge is at
  `a − F + p (L + F)` (or `a + L + F − p (L + F)` when travelling backwards) and the new picture has
  alpha `clamp(d / F + 1, 0, 1)`, `d` being how far the point lies behind the edge.
- `slide`: both pictures move left by `e · B.w`; the new one starts one `B.w` to the right, so it
  follows the old one in.
- `zoom`: the old picture is enlarged about the centre of `B` by `1 + 0.35 e`; the new one is drawn
  over it with alpha `p`, enlarged by `1 + 0.15 (1 − e)`.
- `circle`: the new picture opens from the centre of `B`. `R = hypot(B.w, B.h) / 2`, `F = 0.15 R`,
  `r = −F + p (R + F)`; at distance `d` from the centre its alpha is `clamp((r − d) / F + 1, 0, 1)`.
- `random`: each picture uses `POOL[floor(hash(image.rev, 7919) · 8)]` with `POOL = fade, wipe,
  wipe-left, wipe-down, wipe-up, slide, zoom, circle`.

While a transition runs, an outgoing video keeps playing (its sound stops when the transition
starts). The Mac feed asks for the picture after a video `2000 + 1500` ms plus the host's measured
preparation time before the video ends (without the `1500` when the transition is `none`), so the
transition runs over the video's last moments.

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
- Alongside the stats each device entry carries `"ip"`: the IPv4 address the device last said
  hello from (not persisted, absent until then and for a browser on the host's own machine), and
  `"mac"`: its hardware address when the host can look it up (desktop host, from the machine's
  ARP table). They are for reserving addresses in the router; frames ignore them.
- A bridge on the host's own machine (web frame, PC frame) sends `{"type":"via","addr":"a.b.c.d"}`
  before `hello` to name the browser it speaks for. The host honours `via` on loopback sockets only.

## Camera turn

There is no face tracking: frames never analyse the camera and nothing about it leaves the phone.
Instead the wall can take a **camera turn**, during which every phone is a live mirror of its own
front camera.

- `state.cameras` (boolean, top-level in `state`, **default false**; a frame treats a missing field
  as false). Persisted by the host with the rest of the state.
- Any socket → host: `{"type":"setCameras","on":true|false}`. Non-boolean `on` is ignored. The host
  updates `state.cameras` and broadcasts `state` if it changed. Works without `hello`.
- While `cameras` is true and the frame is in photo mode, it shows its own front camera's live
  preview instead of everything it would otherwise show in photo mode (picture or stream, overlays,
  ball, clock, ripples, mood tint): full screen, filling the screen (aspect-fill, centred, cropped),
  upright in the interface orientation as mounted, and mirrored like a mirror. Brightness dimming
  still applies. Arrange mode, dialogs and the debug HUD are drawn on top as usual.
- The video never leaves the phone: no capture is stored or sent.
- A frame asks for camera permission the first time it is needed, only then. A frame with no front
  camera, no permission, or a camera error keeps showing what it showed before (picture or stream).
- While `cameras` is false a frame releases its camera entirely (the OS camera indicator goes out).
  The camera is only started once the frame has received a `state` with `cameras: true`.
- Android below 5.0 uses the old `android.hardware.Camera` API; 5.0+ uses CameraX or camera2.
- The desktop host's renders (stream and web frames) ignore `cameras`: a web frame keeps showing
  the picture.
- The Mac feed owns the timing (server README, "Camera turn"): it sends `setCameras` true at the
  start of a turn and false at its end, and false whenever it connects to a host.

## Tilt

The wall may lean back (e.g. standing on a table). Everything above stays in the wall's own frame
(x right, y down the wall, z out of the wall into the room); tilt only refines it.

- Frame → host, once a second after `hello`: `{"type":"sense","gravity":[gx, gy, gz]}`: the
  accelerometer's gravity in m/s² in the device's interface axes as mounted (`+x` right, `+y` down
  the screen, `+z` out of the screen toward the viewer), averaged over the last ~0.5 s; null when
  unavailable. It points toward the ground: a device standing upright gives about `[0, 9.8, 0]`;
  one leaning back by θ gives about `[0, 9.8·cos θ, −9.8·sin θ]`. `sense` carries nothing else; a
  host ignores any other field in it.
  - Android: `Sensor.TYPE_GRAVITY` if present, else low-passed `TYPE_ACCELEROMETER`. Android's
    sensor axes are the natural portrait axes with `+y` toward the top and `+z` out of the screen,
    and report the reaction (pointing up): negate, flip `y`, then rotate by `rotation` into the
    interface axes.
  - iOS: `CMMotionManager.gravity` (in g, ×9.81; its axes have `+y` toward the top and `+z` out of
    the screen, and gravity already points down): flip `y`, then rotate into the interface axes.
- The host validates it (three finite numbers with length 2–20, else null; at most 8 `sense` per
  second per socket, extra ones dropped; ignored before `hello`) and works out the wall's **down**
  direction: the unit average of the fresh (≤ 3 s) gravity vectors of all devices. Its tilt (degrees
  leaning back) is `atan2(−down.z, down.y)`. State gains `"tilt": {"down": [x, y, z], "deg": 12.3}`
  or null when no device reports gravity; it rides along with the next state like device stats (no
  extra broadcast). `sense` is not forwarded to anyone.

Removed: face reports in `sense`, `watchSense`, `calibrate` / `calibration` (message and state
field) and `effects.audience`. A host ignores them if an older client still sends them.

## 3D window (desktop host)

- `effects.window` (boolean, default false; persisted). While on, the stream host draws a 3D scene
  seen through the wall as if it were a window, instead of the picture. Overlays, ripples and the
  mood tint still apply. Frames that render locally ignore it.
- Eye point `E`: 1.5 m out from the wall's centre, drifting slowly, so the scene has depth. (There
  is no head tracking.)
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
- `GET /nav?id=&axis=x|y&dir=1|-1` – a swipe (≥ 15 mm within 600 ms, more than twice as far along
  one axis as the other) in the page's own axes: toward its left or top → `1`, else `-1`; `axis`
  missing means `x`. The host turns it into `nav` for the way the device is mounted and ignores a
  swipe that is not sideways for the viewer.
- **Rotation:** a browser cannot force its orientation, so the page is always drawn in the browser's
  own axes and the host makes up the difference. The slice is rendered upright for the device as
  mounted and the JPEG is then turned by `rotation` the other way (180 → half a turn; 90 → a quarter
  turn counter-clockwise; 270 → a quarter turn clockwise). The `hello` the host sends for the browser
  has width and height swapped while `rotation` is 90 or 270.
- A browser that asks for nothing for 10 s is dropped and its device goes offline. Live sessions
  are kept alive with `ping` every 5 s.

# Chimes (v5)

Westminster Quarters played by the whole wall at once, in four-part harmony: on every note of the
tune every app frame (Android and iOS; not web frames, not the desktop host) strikes at the same
shared wall time, each playing its own voice of the chord, so together the phones sound the
harmonized tune.

## State

```json
"chimes": { "on": false, "volume": 0.6 }
```

- Top-level in `state`. Defaults when missing: `on` false, `volume` 0.6. `volume` 0–1 multiplies
  the device's own media volume. Persisted by the host.

## Messages

Frame (or feed) → host:

| type         | fields                     | effect |
|--------------|----------------------------|--------|
| `setChimes`  | any of `on` (bool), `volume` (number) | Updates those fields (`volume` clamped 0–1, invalid values ignored), broadcasts state if changed. Works without `hello`. |
| `chimeNow`   | –                          | Host plays the full hour chime (quarter 4) with strikes for the current local hour, now, whether `on` is true or not. Max 1 per 10 s per socket. Works without `hello`. |

Host → every control socket (event, not part of state):

```json
{"type":"chime","at":1796340600000,"volume":0.6,"players":["<id>","<id>"],
 "notes":[{"voice":0,"hz":415.30,"t":0,"hour":false},{"voice":1,"hz":164.81,"t":0,"hour":false}, ...]}
```

- `at`: host wall time (ms) of the first note. `t`: ms after `at`. `voice`: 0–3. `hz`: the
  pitch, 20–2000. `hour`: true for hour strikes (longer bell, see below).
- `players`: ids of the online app frames (`platform` `android` or `ios`) whose device has
  `chimes` true, sorted by `order` (then id). With `n` players, a frame at index `i` plays every note whose voice `v` has
  `v mod n == i` when `n ≤ 4`; when `n > 4`, the frame at index `i` plays voice `i mod 4`
  (voices are doubled). A frame not in `players` plays nothing. No players → no event.
- A frame plays each of its notes at wall time `at + t` (using its wall-time offset, as for
  streams). Notes already more than 200 ms late are skipped.

## Muting one device

- Each device in `state.devices` carries `"chimes": <bool>` (default true; a missing field means
  true). Persisted with the device.
- `setDevice` accepts `chimes` (boolean) alongside its other fields; non-boolean is ignored.
- A device with `chimes` false is left out of `players`, so the other frames cover all voices.
  Frames need no change for this: the host decides the players.

## When the host chimes

- Automatically while `chimes.on`, at every quarter hour of the host's local time
  (`tzOffsetMin`): minute 15 → quarter 1, 30 → 2, 45 → 3, 00 → 4 plus the hour strikes.
  There is no silent period: it chimes around the clock.
- The event is broadcast 1500 ms before `at`, and `at` is the exact quarter boundary.
- `chimeNow`: `at` = host now + 1500 ms, quarter 4 plus strikes for the current local hour.

## The tune

Melody bells (E major):

| bell | note | Hz |
|------|------|--------|
| 0    | G♯4  | 415.30 |
| 1    | F♯4  | 369.99 |
| 2    | E4   | 329.63 |
| 3    | B3   | 246.94 |

Changes (bell numbers):

1. 0 1 2 3
2. 2 0 1 3
3. 2 1 0 2
4. 0 2 1 3
5. 3 1 0 2

Quarter 1 plays change 1; quarter 2: 2, 3; quarter 3: 4, 5, 1; quarter 4: 2, 3, 4, 5.

Timing: notes of a change are 750 ms apart; the next change starts 1500 ms after the last note
of the previous one. Hour strikes: `h12` times (12-hour clock, 12 for noon/midnight), the first
3000 ms after the last note of the last change, then every 2500 ms.

## The harmony

Every melody note is one chord of four notes, all with the same `t`:

- voice 0: the melody bell itself;
- voices 1, 2, 3: from the chord chosen for that note, in this table (Hz). No voice goes below
  B3 (246.94 Hz), the lowest melody bell: low notes sound muddy on small phone speakers, so the
  bass (voice 1) and any other chord note that would fall lower is written an octave or more up:

| melody note | position in its change | chord | voice 1 (bass) | voice 2 | voice 3 |
|-------------|------------------------|-------|----------------|---------|---------|
| G♯4 | any       | E major (I)  | E4 329.63  | B3 246.94 | E4 329.63 |
| F♯4 | any       | B major (V)  | B3 246.94 | D♯4 311.13 | B3 246.94 |
| E4  | last      | E major (I)  | E4 329.63  | G♯4 415.30 | B3 246.94 |
| E4  | not last  | A major (IV) | A4 440.00 | C♯4 277.18 | A4 440.00 |
| B3  | last      | B major (V)  | B3 246.94 | F♯4 369.99 | D♯4 311.13 |
| B3  | not last  | E major (I)  | E4 329.63  | G♯4 415.30 | E4 329.63 |

Hour strikes are an E major chord, all four voices at once, `hour: true`:
voice 0 E4 329.63, voice 1 E4 329.63, voice 2 G♯4 415.30, voice 3 B3 246.94.

## The sound (identical on both platforms)

A plain sine wave per note, mono, 44 100 Hz, 3.0 s long (5.0 s for hour notes). For a note of
frequency `f`, sample `i` (`t = i / 44100`):

```
s(t) = 0.5 · volume · A(t) · e^(−t / D) · sin(2π · f · t)
```

- `A(t)`: 10 ms linear attack (0 → 1), then 1; and a 50 ms linear fade to 0 at the very end.
- `D` = 0.8 s (1.6 s for hour notes).
- `volume` is the event's `volume`. The 0.5 keeps four overlapping notes on one phone below
  clipping and keeps small speakers from buzzing. Overlapping notes are mixed (summed, clipped
  to ±1). Sounds may be cached per (`hz`, `hour`) at volume 1 and scaled when played.

## Playing in sync

A note must come out of the speaker at its wall time, not merely be handed to the audio system
then. Each frame compensates for its own output latency:

- **Android:** keep one `AudioTrack` (streaming mode) running from shortly before the first note
  until the last note has finished. Map frame positions to time with `AudioTrack.getTimestamp`
  (`framePosition` ↔ `nanoTime`) and write each note into the stream at the frame that will be
  presented at its wall time. Until a timestamp is available, use
  `AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER`-based latency or 100 ms as an estimate, and
  refine once it is.
- **iOS:** schedule each buffer at an `AVAudioTime` host time equal to the note's wall time
  minus `AVAudioSession.outputLatency` minus `ioBufferDuration`.
- Notes whose sound would start more than 200 ms late are skipped.

# Clock (v6)

A very small digital clock that bounces around the wall, DVD-logo style, changing colour on every
bounce. Like the ball it only ever travels over screens: it never spends time in a bezel or a gap
between devices. The host owns the motion; frames only draw.

## State and messages

```json
"effects": { "...": "as before", "clock": false },
"clock":   { "x": 50.0, "y": 40.0, "vx": 4.330127018922194, "vy": 2.5, "at": 1796155079788, "n": 0 }
```

- `effects.clock`: boolean, default false (also what a frame assumes when it is missing).
  Persisted by the host with the other effects. `setEffects` accepts `clock` (true/false; anything
  else is ignored).
- `clock` (top-level in `state`) is non-null exactly when `effects.clock` is true; a frame treats a
  missing `clock` as null and draws nothing. It is not persisted. It is one straight segment of the
  motion: the **centre of the plate** was at (`x`,`y`) world mm moving at (`vx`,`vy`) mm/s at host
  time `at` (ms); `n` is the number of bounces so far (a 64-bit integer).
- There is no on-device control; it is switched from the Mac feed's control page
  (`POST /api/effects` with `{"clock": true|false}`).

## The time shown

```
m      = floor((W + tzOffsetMin * 60000) / 60000)     // local minutes since the epoch
minute = m mod 60
h24    = floor(m / 60) mod 24
h12    = 12 if h24 mod 12 == 0, else h24 mod 12
```

(`mod` is the non-negative remainder.) The text is `h12` without a leading zero, a colon, then
`minute` as two digits: `9:41`, `12:05`. The colon does not blink.

## Size and layout

All in world mm. The clock is the same physical size on every wall:

```
H  = 5                      // digit height
Wd = 0.5  * H               // digit width
t  = 0.12 * H               // segment thickness; the colon is t wide
g  = 0.2  * H               // gap between neighbouring glyphs
p  = 0.15 * H               // plate padding
Pw = 4 * Wd + t + 4 * g + 2 * p        // plate size: always room for four digits
Ph = H + 2 * p
```

So `Wd` = 2.5, `t` = 0.6, `g` = 1, `p` = 0.75, `Pw` = 16.1, `Ph` = 6.5.

The **plate** is the rect (`left`, `top`, `Pw`, `Ph`) (see Motion), filled black at alpha 0.45.
The glyphs (3 or 4 digits and the colon, `g` between neighbours) form a row
`n * Wd + t + n * g` wide (`n` = number of digits) and `H` high, centred in the plate.

Each digit is a cell `Wd × H` made of up to seven filled, axis-aligned rects (x right, y down,
relative to the cell's top-left):

| segment | x        | y             | w    | h     |
|---------|----------|---------------|------|-------|
| a       | 0        | 0             | Wd   | t     |
| b       | Wd − t   | 0             | t    | H / 2 |
| c       | Wd − t   | H / 2         | t    | H / 2 |
| d       | 0        | H − t         | Wd   | t     |
| e       | 0        | H / 2         | t    | H / 2 |
| f       | 0        | 0             | t    | H / 2 |
| g       | 0        | H / 2 − t / 2 | Wd   | t     |

| digit | segments | digit | segments |
|-------|----------|-------|----------|
| 0     | abcdef   | 5     | acdfg    |
| 1     | bc       | 6     | acdefg   |
| 2     | abdeg    | 7     | abc      |
| 3     | abcdg    | 8     | abcdefg  |
| 4     | bcfg     | 9     | abcdfg   |

The colon is a cell `t × H` with two `t × t` squares, their tops at `0.3 * H − t / 2` and
`0.7 * H − t / 2`. Segments and colon are drawn fully opaque in the clock colour (see Motion).

## Motion (frames)

With `τ = max(0, (W − at) / 1000)`:

```
centre = (x + vx * τ, y + vy * τ)                    // no drag
plate  = (centre.x − Pw / 2, centre.y − Ph / 2, Pw, Ph)
colour = device palette[n mod 10]                    // the ten device colours, 0-based
```

Frames never bounce or clip the clock themselves; they draw it wherever the segment puts it (the
part over a bezel is simply not on any screen).

## Motion (host)

Speed is constant, a slow 5 mm/s at a fixed 30° from horizontal: `|vx| = VX = 5 * cos 30° =
4.330127018922194`, `|vy| = VY = 2.5` mm/s. Only the signs ever change, so the path keeps that
angle and works its way across the frames. `hx = Pw / 2 = 8.05`, `hy = Ph / 2 = 3.25`.

- **Screens** are the screen rects of the online devices (of all devices when none is online),
  the same set the ball uses.
- **Fitting point** nearest to a point `q`: over all screens, the closest point to `q` in the
  screen rect inset by `hx` horizontally and `hy` vertically (an inset never goes past the
  screen's middle).
- **Turning on**: centre = the fitting point nearest `B`'s centre, velocity (+VX, +VY), `n` = 0,
  `at` = now.
- **Next event** of a segment, with `S` the screen the centre is on (on a shared edge, the one it
  is moving into). For each axis, with `e` = the edge of `S` the centre is moving toward:
  - `τe` = the time the centre reaches `e`, and `c` = its other coordinate at `τe`.
  - If another screen lies beyond `e` with `c` inside its span on the other axis (take the
    nearest; overlapping screens do not count), the event is a **crossing** at `τe`: the centre
    jumps to that screen's facing edge, velocity and `n` unchanged.
  - Otherwise the event is a **bounce** at the time the centre reaches `e` inset by `hx` (x axis)
    or `hy` (y axis), never past the screen's middle: that axis's velocity is negated and `n`
    increases by 1.

  The earlier of the two axes' events happens: the host starts a new segment there, `at` = the
  event's host time (rounded to a millisecond), and broadcasts state.
- **Layout changes**: whenever the screens or `B` change (a device moved, calibrated, rotated,
  added, forgotten, gone on- or offline), if the centre is no longer on a screen, it is moved to the nearest fitting point; velocity and `n` are kept.
- With no screens at all the clock sits at `B`'s centre (or 0,0), at rest, until one appears.
- Clock events are not written to disk; they do not count as a change to persisted state.

## Drawing

Photo mode only, over the picture or the idle animation. Draw order becomes: picture (or idle
animation) with transition → ball → **clock** → overlay → ripples → mood tint. World → device
pixels uses the same `ppm` and device origin as the overlays (the clock ignores `view`, drift and
sway, like the overlays). While the clock is on it counts as "something moving" for the redraw
rule. The stream host draws it into every device's stream and the web frames get it from there.

## Test vectors

Time text, from `W` and `tzOffsetMin`:

| W             | tzOffsetMin | text  |
|---------------|-------------|-------|
| 0             | 0           | 12:00 |
| 1796155079788 | −420        | 12:57 |
| 1796155079788 | 330         | 1:27  |
| 1796198400000 | 0           | 8:00  |
| 1796200259999 | −60         | 7:30  |
| −60000        | 0           | 11:59 |

Host motion, two screens A = (0, 0, 60, 100) and C = (70, 0, 60, 100) (a 10 mm gap), with
`hx` = 8.05, `hy` = 3.25 and `VX` = 4.330127018922194:

- From centre (50, 50), velocity (VX, 2.5), `at` = 0: the centre reaches A's right edge (x = 60) at
  τ = 10/VX = 2.309401… s with y = 55.773502…; C is beyond, so it crosses: new segment
  (70, 55.773502…, VX, 2.5), `at` = 2309, `n` = 0.
- From centre (100, 50), velocity (VX, 2.5), `at` = 0: C's right edge has nothing beyond it, so it
  would bounce at x = 130 − 8.05 = 121.95, τ = 21.95/VX = 5.069135… s; the bottom bounce is at
  y = 100 − 3.25 = 96.75, τ = 18.7 s. The x bounce comes first: new segment
  (121.95, 62.672838…, −VX, 2.5), `at` = 5069, `n` = 1.

# Info pages (v7, desktop host)

Every so often the desktop host stops showing the picture and shows three pages one after
another, each of them whole on every screen: a clock, the weather and a traffic map. The host draws them; frames only show the stream
(or the web frame's JPEGs). Frames without a stream keep showing their normal local rendering.

## State and messages

```json
"info": { "on": false, "everySec": 300, "pageSec": 20, "mapEverySec": 1200, "lat": null, "lon": null, "zoom": 12,
          "hasKey": false, "weather": "off", "traffic": "off" }
```

- Desktop host only (a host without it has no `info` in state and ignores `setInfo`). Persisted,
  except `weather` and `traffic`.
- `on`: boolean, default false. `everySec`: 60–86400, default 300. `pageSec`: 5–300, default 20.
  `mapEverySec`: how old the traffic map may get before it is fetched again, 60–86400, default 1200.
  `lat` −90…90 and `lon` −180…180 (numbers, or null = not set). `zoom`: map zoom, integer 3–18,
  default 12.
- The Google Maps API key is never sent in `state`; `hasKey` says whether one is stored.
- `weather`, `traffic`: `"off"` (cannot be shown: info off, no location, or for traffic no key),
  `"waiting"` (not fetched yet), `"ok"`, or `"failed"` (the last fetch failed and there is nothing
  to show).
- New control message `setInfo` with any of `on`, `everySec`, `pageSec`, `mapEverySec`, `lat`, `lon`, `zoom`,
  `key`. Numbers are clamped to the ranges above (`zoom` rounded); `lat`/`lon` accept null; a
  field of the wrong type is ignored. `key` is a string of at most 128 characters from
  `A-Z a-z 0-9 _ -`; `""` removes the stored key; anything else is ignored.
- Set from the Mac feed's control page: `POST /api/info` with the same fields.
- New control message `showInfo` with `page`: `"clock"`, `"weather"` or `"traffic"`. The host shows
  that page now for one page slot (`pageSec`), whatever the schedule says and also while `on` is
  false: it fades in over the picture for `F` ms and the picture fades back in over the `F` ms after
  the slot. The weather is fetched first if there is none; the traffic map is always fetched anew
  (the last one fetched is shown if that fails). A page that cannot be made (no location, no key,
  nothing fetched) is not shown, and neither is anything while a screen is shared. Any other `page`
  is ignored; no state changes. A second `showInfo` replaces the first. From the control page:
  `POST /api/info/show` with `{"page": …}`.

## Schedule

With `W` the host's clock in ms, `E = everySec * 1000`, `P = pageSec * 1000`:

```
c     = W mod E                       // position in the current cycle
pages = [clock, weather if it has data, traffic if it has data]
i     = floor(c / P)                  // page i is on while i < pages.size
```

So the pages start on every multiple of `everySec` since the epoch (with the default, at :00, :05,
:10 … past the hour). A page without data is left out and the pages after it move up. If
`pages.size * P > E` the later pages are cut off by the next cycle. Nothing is shown while `on` is
false.

Cross-fade `F = 1000` ms: each page fades in over the first `F` ms of its slot on top of what was
there before (the picture for the first page, the previous page otherwise), and the picture fades
back in over the first `F` ms after the last page's slot. The alpha is linear.

The slideshow keeps running underneath; `state.image` is not changed by the pages.

## Drawing

Every device shows each page whole, scaled down onto its own screen: the page is painted in the
shape of that screen (same aspect) and fills it, still, level and sharp (no Motion v3, no sway, no
view changes, no overlays, no ripples, no ball, no bouncing clock, no mood tint). Nothing spans the
wall and nothing moves: every screen shows the same page at the same time.

The traffic map is one map for all screens: each screen shows it centred on `lat`, `lon`, cropped
to fill its own shape, with the attribution in its own bottom corners.

- **Clock**: black page; the host computer's local time as `h:mm` (12-hour, no leading zero) with
  `AM`/`PM`, and under it the weekday and date (`Thursday, December 10`).
- **Weather**: the place name, the current temperature in °F and conditions, today's high and low,
  and a row of the next days (name, conditions, high/low).
- **Traffic**: a road map centred on `lat`, `lon` at `zoom` with live traffic, with Google's
  attribution (the text "Google Maps" and the copyright line) in a bottom corner.

## Data

- Weather: US National Weather Service, no key. `GET https://api.weather.gov/points/{lat},{lon}`
  (4 decimals) gives `properties.forecast`, `properties.forecastHourly` and
  `properties.relativeLocation.properties.city`/`state`. "Now" is the first period of the hourly
  forecast; the days come from the periods of `forecast` (`name`, `isDaytime`, `temperature`,
  `shortForecast`). Refreshed every 15 minutes while `on`; the last good data is kept for up to
  3 hours if a refresh fails. Requests carry `User-Agent: photowall-host`.
- Traffic: Google Map Tiles API. `POST https://tile.googleapis.com/v1/createSession?key=…` with
  `{"mapType":"roadmap","language":"en-US","region":"US","layerTypes":["layerTraffic"],
  "overlay":false,"scale":"scaleFactor2x","highDpi":true}`, then
  `GET https://tile.googleapis.com/v1/2dtiles/{z}/{x}/{y}?session=…&key=…` for the tiles under
  the map (tile size from the session reply; the map is as wide as the widest page and as high as
  the highest), and
  `GET https://tile.googleapis.com/tile/v1/viewport?session=…&key=…&zoom=…&north=…&south=…&east=…&west=…`
  for the copyright line. A new session is made when the stored one is within a day of its
  `expiry`. The map is fetched during the 60 s before a cycle's pages start, only while at least one
  device is online, and only when there is none or the one there would be `mapEverySec` old or
  more at that cycle's start; in between the cycles show the map they have (a cycle shows the map
  that was there when it began). A `showInfo` for the traffic page fetches a new map, which then
  counts as the newest. If fetching fails the old map stays for one more cycle. Tiles are kept in
  memory only.
