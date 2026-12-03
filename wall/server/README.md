# Photo Wall image feed

Runs on a Mac next to the Photo Wall. It serves the pictures in a folder over
HTTP and tells the wall's host (the Android phone) which one to show, as a
slideshow. The phone stays the host: if this Mac is off, the wall simply keeps
its last picture.

Needs Node.js 20 or newer (built with 22). No npm packages.

## Run

```sh
cd wall/server
npm start                          # finds the wall with Bonjour
npm start -- --host 192.168.1.50   # or name the host yourself
```

Then open `http://localhost:47900/` (or `http://<this-mac>:47900/` from a
phone) to pick pictures, pause, change the interval, upload and delete.

Put pictures in `wall/server/pictures/` or upload them from the page. jpg,
png, gif and bmp are used as they are. Formats the wall's phones cannot read
are converted on the Mac and the converted copy is what the wall gets:

- heic/heif and still WebP become JPEG (PNG if transparent) with macOS's `sips`;
- animated WebP becomes an animated GIF with `ffmpeg` (`brew install ffmpeg`),
  sized to fit what the wall can play.

Videos (mp4, mov, m4v, webm; uploads up to 2 GB) can be added too. They need
the Mac wall host, play once with sound, and the slideshow waits for the video
to end before moving on. A phone host refuses them and the feed skips ahead.

A picture that cannot be converted is refused at upload, or listed under the
grid with the reason if it was put in the folder by hand. Sub-folders,
dotfiles and symlinks are ignored.

## GIPHY

Choose "GIPHY" or "Folder + GIPHY" under *Pictures from* on the control page.
An empty search shows what is trending. You need a GIPHY API key
(developers.giphy.com), given in one of three ways:

- paste it into the *API key* field on the page (kept in `state.json`, which is
  not committed and readable only by you);
- `GIPHY_API_KEY=... npm start`;
- `npm start -- --giphy-key ...` (visible to other users of the Mac in `ps`).

The key is never shown again, logged, or sent to the wall. GIFs are downloaded
to the Mac and served from here; the phone never contacts GIPHY. The list is
refreshed every 30 minutes.

## Wall controls

The page also sets the wall's brightness and effects (drift, transition,
overlay, ball, audience, 3D window, reset view). Swiping left or right on a frame goes to the
next or previous picture. Effects need a wall app that supports them.

## Camera view

The *Camera view* panel shows, live, what each frame's front camera senses
(PROTOCOL.md, "Camera sensing"): a tile per camera with the face boxes it
reports and its status (ok, off, no permission, no camera, error, or stale
after 2 s without a report), and a 3D view of the wall with a ray from each camera
toward the faces it sees and a figure where the person is, with their distance
from the wall, angle from its centre and how many cameras see them. Only
numbers come from the phones, never pictures. Drag to orbit, scroll or pinch to
zoom, double-click to reset.

The *Cameras* switch at the top of the panel turns every frame's camera on or
off (`POST /api/cameras` with `{"on": true|false}`, sent to the host as
`setCameras`). The cameras start off; while off, the frames release them
entirely and their tiles show "off".

The feed asks the host for the reports (`watchSense`) whenever it connects and
passes them to the page over Server-Sent Events (`GET /api/sense`, at most 8
open at a time). The maths is in `lib/sense.js`, which the page loads too.
The 3D view uses three.js 0.187.0 (MIT, `public/vendor/three.LICENSE`),
vendored unmodified as `public/vendor/three.module.js` and `three.core.js`.

## Options

| Flag | Environment | Default | |
|---|---|---|---|
| `--dir <path>` | `PHOTOWALL_DIR` | `./pictures` | picture folder |
| `--port <n>` | `PHOTOWALL_PORT` | `47900` | HTTP port (pictures + control page) |
| `--host <ip>` | `PHOTOWALL_HOST` | Bonjour (`_photowall._tcp`) | wall host address |
| `--host-port <n>` | `PHOTOWALL_HOST_PORT` | `47801` | wall host control port |
| `--state <file>` | | `./state.json` | where interval / paused / shuffle / current picture are remembered |
| `--cache <path>` | | `./.cache` | converted pictures, thumbnails, GIPHY downloads |
| `--gif-max <px>` | | `720` | animated GIFs larger than this (longest side) are shrunk with `ffmpeg` before the wall gets them; originals are kept |
| `--giphy-key <key>` | `GIPHY_API_KEY` | none | GIPHY API key |
| `--giphy-base <url>` | `PHOTOWALL_GIPHY_BASE` | `https://api.giphy.com` | GIPHY API address (for testing) |

The slideshow changes every 60 seconds (3 s – 24 h, set on the page), shuffled
by default.

## Notes

- The Mac's firewall must allow incoming connections to `node`, because the
  phone downloads each picture from this server.
- There is no login: anyone on the network can open the control page. Requests
  from other web sites are refused.
- Uploads are limited to 50 MB, the most the host will download.

## Tests

```sh
npm test
```
