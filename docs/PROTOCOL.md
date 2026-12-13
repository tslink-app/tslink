# TSLink wire protocol v2

The app was called carlink before; the protocol keeps that name in its
internal identifiers (session path `/carlink`, the `carlink-auth-*` and
`carlink-wt-key-v1` labels, the certificate name), so they are unchanged.

Phone (engine) <-> car page (Tesla browser) over WebTransport (HTTP/3, QUIC).

## Connection

- URL: `https://<host>:<port>/carlink`. Defaults: host `9.9.0.1` (car hotspot
  mode), port `4433`. Dev: overrides come from the URL fragment
  `#code=...&host=127.0.0.1&port=24433` (stripped from the address bar on load).
- Certificate: self-signed, verified with `serverCertificateHashes`. The page
  computes the hash itself from the pairing code (see "Certificate" below).
  Pass hashes for **this week and last week** (the server rotates on Monday
  00:00 UTC; a page whose clock is slightly off still connects).
- One session at a time; a new session replaces the old one.

## Streams

1. **Control**: the page opens ONE bidirectional stream right after
   `ready`. Both directions: UTF-8 JSON objects, one per line (`\n`).
   Lines the page sends longer than 16 KiB close the session (phone -> page
   lines can be larger: the apps list carries icons). The first exchange on it is
   authentication (below); nothing else is accepted or sent before it.
2. **Video**: phone opens one unidirectional stream per encoded frame. Stream
   body = 24-byte header + payload. Big-endian:

   | offset | size | field |
   |---|---|---|
   | 0 | 1 | kind: `1` = video |
   | 1 | 1 | flags: bit0 `1` = keyframe, bit1 `2` = skippable (no later frame refers to it; the phone may leave it out under load, other bits reserved, 0) |
   | 2 | 2 | pane id (u16) |
   | 4 | 4 | seq (u32, per pane, starts at 0 per session) |
   | 8 | 8 | pts in microseconds (u64, encoder clock) |
   | 16 | 8 | send time: when the phone's stream for the frame is open, just before writing, in microseconds on the same clock as pts (u64; older phones: since session start) |
   | 24 | .. | Annex B access unit (H.264 or HEVC per the `pane` message) |

   Keyframes start with SPS/PPS (and VPS for HEVC), so the decoder can be
   (re)configured from any keyframe. Streams may complete out of order
   (keyframes are larger and finish later than the deltas after them); the
   page buffers frames by seq per pane, also while waiting for a keyframe,
   and starts decoding at the keyframe, discarding anything older. seq wraps
   at 2^32 (compare with serial-number arithmetic). The phone never sends a
   delta after a gap without a keyframe first; after a gap the page waits for
   the next keyframe. Phone sends frames oldest first (keyframes may be
   prioritized).

   Header golden vector (hex, 24 bytes): kind 1, flags 1, pane 0x0102, seq
   0xFFFFFFFE, pts 2^40+5, send 123456789 ->
   `01 01 0102 fffffffe 0000010000000005 00000000075bcd15`.
3. **Datagrams**: the page sends 16 bytes every 20 ms (RTT + Wi-Fi keepalive):
   a little-endian f64 `performance.now()`, then 8 zero bytes. The phone echoes
   it with bytes 8..16 set to its monotonic clock in microseconds (u64 little
   endian, the same clock as the frame pts), so the page can map frame
   timestamps to its own clock. Anything else is echoed back unchanged (older
   pages send 8 bytes).

## Authentication (required, before anything else)

The certificate only proves the phone to the page. The page proves it knows
the pairing code:

1. Page opens the control stream and writes nothing yet.
2. Phone writes `{"t":"challenge","v":2,"nonce":"<base64 of 32 random bytes>"}`.
3. Page writes `{"t":"auth","mac":"<base64>"}` where
   - `K = SHA-256("carlink-auth-key-v1:" + normalizedCode)` (32 bytes; a
     different label from the certificate key)
   - `mac = HMAC-SHA256(K, "carlink-auth-v1|" || nonceBytes)` (ASCII label
     bytes followed by the 32 raw nonce bytes)
4. Phone verifies (constant time) and writes `{"t":"authok"}`; then the page
   sends `hello` etc. On failure the phone closes the session (code 1, reason
   `auth`) and delays further attempts from that address (1 s doubling to 60 s).
5. Timeouts: 5 s for each step. Datagram echo and video start only after
   `authok`.

Test vector: code `abcd-efgh-jklm`, nonce = bytes 0..31 (`00 01 02 ... 1f`)
-> mac (hex) `6b5183c6e69c925ba2965bdb3a9b95730378219ba4f8fb84147ca63b33aaf1ad`.

The phone accepts sessions only from the car hotspot subnet (`9.9.0.0/24`) in
normal use; dev builds may allow any address.

## Control messages

Page -> phone:

```json
{"t":"hello","v":2,"w":1920,"h":1200,"dpr":1,"codecs":["h264","hevc"],"icons":"hash"}
{"t":"layout","panes":[{"id":0,"w":1824,"h":1200,"dpi":200}]}
{"t":"apps"}
{"t":"app-icons","pkgs":["com.waze","com.spotify.music"]}
{"t":"launch","pane":0,"pkg":"com.google.android.apps.maps","cls":"com.google.android.maps.MapsActivity"}
{"t":"touch","pane":0,"a":"down","id":0,"x":512.0,"y":300.5,"ts":81234.5}
{"t":"key","pane":0,"k":"back"}
{"t":"keyframe","pane":0}
{"t":"notif-open","id":"n3f9a1c"}
{"t":"close","pane":0,"pkg":"com.waze"}
{"t":"close-all","pane":0}
```

- `touch.ts`: when the touch happened (page clock, ms, optional). The phone
  anchors it at each gesture's first touch and stamps the injected events
  with it, so network jitter doesn't make a steady drag uneven (never ahead
  of the phone's clock; re-anchored after a 150 ms hiccup).
- `touch.a`: `down` | `move` | `up` | `cancel`. `id` = pointer id
  (`PointerEvent.pointerId` mapped to small ints 0..9). x/y in pane pixels
  (pane canvas coordinates, i.e. video pixels).
- `key.k`: `back` | `home` (home = page shows its launcher; the phone may
  ignore it).
- Limits enforced by the phone: up to 4 panes (ids 0-3), w/h 320-4096 (even),
  dpi 72-640, pointer ids 0-9, `launch` only for apps from the `apps` list.
  Anything else is answered with `{"t":"error","msg":"..."}` (generic text).
- `close` / `close-all`: remove that app's tasks (or every task) from the
  pane's display, like swiping them away in recents; no force-stop, so
  notifications and background work continue. The page brings up the next
  app first (a plain `launch`), so nothing else flashes on the car.
- `notif-open`: the driver tapped a notification banner; the phone opens it
  on pane 0 (the app's content intent, or the app itself). Unknown ids are
  ignored.
- `layout.dpi`: the page's density for the pane; a change re-creates it. The
  phone then gives the car display its own density and a logical size with
  600 dp on the short side (Compact: 640 dp), scaled down to the stream, because
  some apps (React Native) size themselves with the phone's density. Touch
  coordinates stay in stream pixels; the phone scales them.
- `app-sizes`: `{"t":"app-sizes","apps":{"<package>":"compact"}}`, the per-app
  Size overrides from the hold menu (an app not listed is Normal; at most 64).
  Sent before the first `layout` of a session and on every change.
- `delay`: `{"t":"delay","p95":41.5,"fps":60,"stalls":0,"dec":3.1,"phone":12.3,"first":5,"rest":4,"wait":0}`,
  once a second while frames arrive: the worst pane's 95th percentile of
  capture-on-the-phone to decoded-on-the-page time over the last second, in
  ms, with that pane's frames drawn, stalls so far and the p95 of each stage
  (decode; phone: capture to sent; first: sent to first byte; rest: first to
  last byte; wait: received to decode). Stage fields may be missing. The
  phone only uses `p95` for the frame rate and writes the rest to its drive
  log. The page only sends it once the phone has
  put its clock in a ping echo (older phones close the session on unknown
  messages). A report is late when it is more than 15 ms above the lowest
  report of the last minute (the link's own floor: frames are queueing, not
  just a slower link), but always above 35 ms and anything above 60 ms regardless. When two of the last three reports
  are late, the phone stops sending skippable frames (60 fps becomes 30);
  after two seconds, each report within 7.5 ms of the floor (at least 25 ms,
  at most 50 ms) adds back a tenth of them (about 3 fps); anything in between holds.
  A skippable frame is only left out if it comes less than 17.5 ms after the
  last frame sent, so a 30 fps app or a lone update is never thinned, and one
  that doesn't fit the send queue is dropped without waiting for a keyframe.
  Never forwarded to the app.
- `layout`: the page decides pane sizes (main area = screen minus the app
  sidebar). Width and height must be even. The phone (re)creates one virtual
  display + encoder per pane.

Phone -> page:

```json
{"t":"hello","v":2,"device":"Pixel 9 Pro","android":36}
{"t":"pane","id":0,"w":1824,"h":1200,"codec":"h264","front":"com.waze"}
{"t":"apps","list":[{"pkg":"...","cls":"...","label":"Maps","cat":"nav","ih":"5f3a9c1e-4180"}]}
{"t":"app-icons","list":[{"pkg":"...","ih":"5f3a9c1e-4180","icon":"data:image/png;base64,..."}]}
{"t":"launched","pane":0,"pkg":"..."}
{"t":"error","msg":"..."}
{"t":"notif","id":"n3f9a1c","pkg":"com.whatsapp","app":"WhatsApp","title":"Alice","text":"On my way","icon":"data:image/png;base64,...","kind":"msg"}
{"t":"notif-gone","id":"n3f9a1c"}
{"t":"notif-reset"}
```

- `apps`: if the page's `hello` had `icons: "hash"`, no icons, only `ih`, a
  short hash of each icon (otherwise icons inline, as before). The page keeps
  icons (IndexedDB) and asks for missing or changed ones with `app-icons`
  (up to 400 packages) once video is running; the phone answers in batches
  of 16, 40 ms apart, so the first frames get the link.
- `apps.cat`: launcher group, `nav` | `energy` | `music` | `video` | `social` | `work` | `other`
  (known apps first, then the app's declared category). Missing or unknown
  = `other`. The page shows the groups in that order.
- `notif.replay`: true on the re-sends after a reconnect (calls in progress and
  notifications under 5 minutes old); the page skips ones the driver already
  opened or dismissed.
- `notif-reset`: drop every shown notification (banners and tray): the phone
  re-syncs, or notification access was turned off.
- `notif`: a phone notification worth showing in the car (new or updated;
  same `id` replaces the earlier one). `kind`: `msg` | `call` | `nav` |
  `other`. Limits: `id` up to 64 chars of `[A-Za-z0-9_-]`, `title` up to 120,
  `text` up to 300 (either may be empty), `icon` (optional) up to 16 KB.
  Ongoing, silent, media and TSLink's own notifications are not sent.
  `notif-gone`: dismissed or cancelled on the phone. After the phone's
  `hello` it re-sends active calls and notifications from the last 5
  minutes (up to 10); the page clears
  its banners on each new session. Length limits count UTF-16 code units on
  the phone; the page also truncates (by code point) and accepts icons up to
  16384 characters. `app` up to 60 chars.
- `pane` gives the size actually encoded. It can be smaller than the layout
  asked for (same aspect ratio, aligned) when the phone's encoder can't do
  the requested size; the page scales the video and maps touches to it.
- On each new session the page re-sends `launch` for the app it last showed,
  so a restarted phone engine resumes it.

## Certificate (must match `core/src/cert.rs` byte for byte)

- Code normalization: keep ASCII letters/digits, uppercase.
  `"abcd-efgh-jklm"` -> `"ABCDEFGHJKLM"`.
- Private key: `d = SHA-256("carlink-wt-key-v1:" + normalizedCode)` as a
  big-endian P-256 scalar. If `d == 0` or `d >= n`, `d = SHA-256(d)` and repeat.
- Week: `notBefore` = Monday 00:00:00 UTC of the current week (Unix seconds
  `345600 + floor((t - 345600) / 604800) * 604800`; 345600 = Monday 1970-01-05); `notAfter` = notBefore +
  13 days.
- DER (all lengths minimal DER; long form `0x81 nn` / `0x82 nn nn` when >= 128):

```
Certificate ::= SEQUENCE {
  tbs SEQUENCE {
    [0] EXPLICIT INTEGER 2                     -> A0 03 02 01 02
    serial INTEGER notBefore (unsigned, minimal, leading 00 if high bit set)
    SEQUENCE { OID 1.2.840.10045.4.3.2 }       -> 30 0A 06 08 2A 86 48 CE 3D 04 03 02
    issuer  SEQUENCE { SET { SEQUENCE { OID 2.5.4.3 (06 03 55 04 03), UTF8String "carlink" (0C 07 ...) } } }
    validity SEQUENCE { UTCTime notBefore, UTCTime notAfter }   (UTCTime "YYMMDDHHMMSSZ", tag 17)
    subject = same bytes as issuer
    SubjectPublicKeyInfo SEQUENCE {
      SEQUENCE { OID 1.2.840.10045.2.1 (06 07 2A 86 48 CE 3D 02 01), OID 1.2.840.10045.3.1.7 (06 08 2A 86 48 CE 3D 03 01 07) }
      BIT STRING 00 || 04 || X(32) || Y(32)
    }
    [3] EXPLICIT SEQUENCE {                    -> A3 len 30 len ...  (Chromium rejects certs without extensions)
      SEQUENCE { OID 2.5.29.15 (06 03 55 1D 0F), BOOLEAN TRUE (01 01 FF), OCTET STRING { BIT STRING 03 02 07 80 } }   keyUsage: digitalSignature
      SEQUENCE { OID 2.5.29.37 (06 03 55 1D 25), OCTET STRING { SEQUENCE { OID 1.3.6.1.5.5.7.3.1 (06 08 2B 06 01 05 05 07 03 01) } } }   extKeyUsage: serverAuth
      SEQUENCE { OID 2.5.29.19 (06 03 55 1D 13), BOOLEAN TRUE (01 01 FF), OCTET STRING { SEQUENCE {} (30 00) } }   basicConstraints
    }
  }
  SEQUENCE { OID 1.2.840.10045.4.3.2 }
  BIT STRING 00 || DER(ECDSA-Sig-Value SEQUENCE { INTEGER r, INTEGER s })
}
```

- Signature: ECDSA P-256 over SHA-256(tbs DER), deterministic nonce (RFC
  6979), **low-S normalized**. r/s as minimal DER INTEGERs.
- Hash passed to `serverCertificateHashes` = SHA-256 of the full certificate DER.

**Test vector**: code `"abcd-efgh-jklm"`, time `1794744000`
(2026-11-15 12:00 UTC, week from 2026-11-09) -> hash
`2fdf659c522b8e77a8d5d86953e1a0b67a313cd615cd5ba265136e5a11486009`.

**Fingerprint** (for comparing both sides by eye, e.g. the page's `?debug=1`
overlay): the first 6 lowercase hex chars of this week's hash (current UTC
time). Test vector above -> `2fdf65`. A mismatch means a different code or a
different week (clock off).

## Pairing with a QR code

1. The car page makes a one-time secret (20 characters from the pairing-code
   alphabet, 100 bits) and shows the link `https://tslink.app/pair#<secret>`
   as a QR code. The secret is the fragment, which browsers never send to a
   server. (Pages before the pairing port showed `TSLINK-PAIR:<secret>`; the
   app no longer accepts that form, since nothing on the phone serves it.)
2. The phone reads it: with TSLink's scanner (Pair a car), or with the
   phone's own camera, which opens the link in TSLink (Android App Link,
   verified by `/.well-known/assetlinks.json`; a link only pairs after the
   user confirms "Pair a car?", since any web page can link there). Without
   TSLink the link shows a static `/pair` page with no script. The app then
   calls `IEngine.startPairing(secret)`.
3. Meanwhile the page waits on the phone's **pairing port** (normal port + 1,
   4434): `https://<phone>:4434/pair`, pinned to a certificate made from the
   public name `TSLINK-PAIRING` (same weekly derivation as the normal one), so
   the handshake succeeds before any scan. Chrome remembers failed
   WebTransport handshakes for 5 minutes and delays new ones up to 60 s; this
   way none fail while the QR code is up. The page sends one line
   `{"t":"pair","tag":"<tag>"}` and waits.
4. Keys, from the secret S (both sides, nothing sent): HKDF-SHA256(ikm = S,
   salt = `tslink-pair-v1`), info `id` and `box`, 32 bytes each.
   tag = base64url(HMAC-SHA256(idKey, `tslink pair`)).
5. On the scan the engine sends the page waiting under that tag (or the first
   to arrive within 2 minutes) `{"t":"paired","nonce":"...","box":"..."}`:
   box = base64url(AES-256-GCM(boxKey, nonce, pairing code)). Once; then the
   phone closes. Test vectors: core/src/pair.rs, web/src/pairsession.test.ts.
6. The page opens the box (one that doesn't open is ignored), stores the code
   and the address, and connects to 4433 as usual. The normal engine kept
   running throughout.

Security: anyone on the hotspot can complete TLS on the pairing port and even
sit in the middle, but without the secret (only ever on the car's screen) can
neither read the code nor make the page accept a forged one; a replayed tag
gets a box it can't open. The port serves nothing but sealed codes, only to
the car subnet, at most 8 waiting pages, each for at most 3 minutes. The phone
app shows the address that got the code: if the car didn't connect, someone
else who saw the QR code may have raced it, and "Unpair all cars" (a new code)
revokes it.

Typing the code on the page stays available ("Type the code instead").

## Now playing

Phone to car, whenever the phone's current media session changes (and after
`hello`):

```
{"t":"media","pkg":"com.spotify.music","app":"Spotify","title":"Song","artist":"Band","playing":true,"prev":true,"next":true,"art":"data:image/jpeg;base64,..."}
{"t":"media","none":true}
```

Limits: title and artist 120 characters, app 60, `art` a JPEG or PNG data URL
of at most 32 KB (160 px). `prev`/`next`: whether the player supports them.

Car to phone: `{"t":"media-cmd","a":"play"}` with `a` one of `play`, `pause`,
`next`, `prev`. The phone app runs it on the media session (it reads sessions
with its notification access); without notification access nothing is sent.

## Phone status

Phone to car after `hello`, then whenever it changes (checked every 10 s):

```
{"t":"phone","bat":76,"chg":true,"sig":3,"net":"LTE","link":"car hotspot 5 GHz channel 40, 80 MHz"}
```

`bat` 0-100, `chg` charging, `sig` signal bars 0-4 (-1: no service), `net`
one of `5G`, `LTE`, `3G`, `2G` or empty. Parts the phone can't read are left
out. The page shows them above the sidebar clock. `link` (text, at most 160
characters shown): the car hotspot's band, channel and width, and the
phone's own Wi-Fi if it is on one, e.g. `car hotspot 5 GHz channel 40, 80 MHz
· phone Wi-Fi 5 GHz channel 40 (same channel)`; the debug view shows it as
`wifi`.

`{"t":"fps","max":45}`: the phone changed how many frames a second it sends at
most (30-60, after `delay` reports); a session starts at 60. The debug view
shows it on the `rate` line.

`pane.front` (optional): the app the phone put back on that pane (the last
one launched there, e.g. after a reconnect or a new layout). A page that
doesn't know what was in front (just reloaded) shows that app instead of
its launcher.

