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

Videos (mp4, mov, m4v, webm, mkv; uploads up to 2 GB) can be added too. They need
the Mac wall host, play once with sound, and the slideshow waits for the video
to end before moving on. A phone host refuses them and the feed skips ahead.

A picture that cannot be converted is refused at upload, or listed under the
grid with the reason if it was put in the folder by hand. Sub-folders,
dotfiles and symlinks are ignored.

## Photo library (random)

For a big photo collection that has an index: an SQLite database with a `files`
table (`path` relative to the collection's folder, `album`, `name`, `ext`,
`kind` `photo` or `video`, `is_motion`, `size`). Name both when starting:

    npm start -- --photos-db "E:\Google Photos\photo-index\photos.db" --photos-root "E:\Google Photos\Takeout\Google Photos"

They are remembered in `state.json`, so a plain `npm start` does it afterwards.
Then choose "Photo library (random)" or one of the combinations under
*Pictures from*. About two dozen random photos and videos are on offer at a
time; each is swapped for a new random one after it was shown.

- The database is only read, and only opened for the moment of a query; the
  collection's files are never changed or deleted ("×" on such a picture only
  takes it off the list).
- Shown: jpg, png, gif, webp, bmp, heic up to 50 MB; mp4, m4v, mov, mkv up to
  200 MB. Other formats (avi, mts, mpg, ...) and Pixel motion clips are passed over.
- The albums `Trash`, `Locked Folder` and `Failed Videos` are never drawn from.
- Needs Node 22.5 or newer (for its built-in SQLite).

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
overlay, ball, clock, 3D window, reset view). The clock is a small digital clock that
bounces around the wall over the screens and changes colour on each bounce; it needs a wall app
that supports it. Swiping left or right on a frame goes to the
next or previous picture. Effects need a wall app that supports them.

Every picture and video of the folder remembers its own view: zoom or move one
(on a frame or from the page) and it comes back like that the next time it is
shown. One that was never moved starts unzoomed and centred. The views are kept
in `state.json` by file name and forgotten when the file is deleted; GIPHY
pictures always start unzoomed.

## Camera turn

With the *Cameras* switch on (next to *Shuffle*), the slideshow includes one
camera turn in every round through the pictures: at a random place in the
round when shuffled, after the last picture otherwise. During a turn every
phone shows a live mirror of its own front camera instead of the picture
(PROTOCOL.md, "Camera turn"); nothing from the cameras leaves the phones. A
turn lasts the normal interval, and the page says "Cameras" under *Now
showing* meanwhile. With no pictures there are no camera turns.

The feed owns the timing: it sends the host `setCameras` true when a turn
starts and false when it ends. Next, previous, picking a picture, pausing,
switching *Cameras* off or sharing a screen ends a turn at once. Turns are only
started by the timer, so stepping through the pictures by hand skips them. The
feed also sends `setCameras` false whenever it connects to a host and when it
shuts down, so a wall is never left on its cameras.

The switch is a setting of the feed, kept in `state.json`, off by default:
`POST /api/cameras` with `{"on": true|false}`. `GET /api/status` reports it as
`cameras`, and `cameraTurn` says whether a turn is in progress.

## Chimes

The *Chimes* panel turns the Westminster quarters on or off and sets their
volume (`POST /api/chimes` with `{"on": true|false, "volume": 0–1}`, either or
both, sent to the host as `setChimes`); *Chime now* plays the full hour chime
right away (`POST /api/chime`, sent as `chimeNow`). While on, the host chimes
every 15 minutes around the clock and each Android or iOS frame plays its own
bells, so the tune moves from phone to phone (PROTOCOL.md, "Chimes (v5)").
The volume multiplies each phone's media volume. `GET /api/status` reports
`chimes` as `{on, volume}` (off at 0.6 when the host does not say), or null
while not connected. The *Devices* table has a *Chime* switch on each Android or
iOS frame that mutes or unmutes just that phone (`POST /api/device-chimes` with
`{"id": "<device id>", "on": true|false}`, sent as `setDevice` with `chimes`; 404
for an unknown id); each device in the status carries `chimes` (true unless the
host says false).

## Info pages

The *Info pages* panel sets up the desktop host's info pages (PROTOCOL.md,
"Info pages (v7, desktop host)"): every so often the wall shows a clock, the
weather and a traffic map instead of the picture. `POST /api/info` takes any of
`{"on": true|false, "everySec": 60–86400, "pageSec": 5–300, "mapEverySec": 60–86400, "lat": −90…90 or
null, "lon": −180…180 or null, "zoom": 3–18, "key": "<Google Maps API key>"}`
(whole numbers except `lat`/`lon`; `"key": ""` removes the stored key) and sends
them to the host as `setInfo`; 400 for anything else, 503 while not connected.
The *Clock*, *Weather* and *Traffic* buttons show that page on the wall right
away for one page time, also while the info pages are off: `POST /api/info/show`
with `{"page": "clock"|"weather"|"traffic"}`, sent as `showInfo` (400 for
anything else, 409 when the host has no info pages, 503 while not connected).
The key is only passed on: the feed does not store it, log it or repeat it in an
error, and the host never sends it back. `GET /api/status` reports `info` as
`{on, everySec, pageSec, mapEverySec, lat, lon, zoom, hasKey, weather, traffic}` (`weather`
and `traffic` are `"off"`, `"waiting"`, `"ok"` or `"failed"`), or null while
not connected or when the host has no info pages (a phone host).

## Options

| Flag | Environment | Default | |
|---|---|---|---|
| `--dir <path>` | `PHOTOWALL_DIR` | `./pictures` | picture folder |
| `--port <n>` | `PHOTOWALL_PORT` | `47900` | HTTP port (pictures + control page) |
| `--host <ip>` | `PHOTOWALL_HOST` | Bonjour (`_photowall._tcp`) | wall host address |
| `--host-port <n>` | `PHOTOWALL_HOST_PORT` | `47801` | wall host control port |
| `--state <file>` | | `./state.json` | where interval / paused / shuffle / cameras / current picture are remembered |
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
