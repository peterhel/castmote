# SVT Play audio sync (constant audio offset) - design

Date: 2026-10-17
Status: approved design, pending spec review

## Problem

When casting SVT Play, the audio can be consistently out of sync with the video
on Peter's playback chain (TV/soundbar). The offset is a **constant shift** for a
given setup - there is no drift to chase, a single fixed correction is enough.
Peter wants a control to nudge the audio earlier/later until lip sync is right.

## Goal

Add an "audio sync" control to SVT casts that shifts the audio by a constant
offset relative to the video, in milliseconds, positive (later) or negative
(earlier).

## Key constraint (why a proxy)

There is **no sender-side audio-delay primitive** in the Google Cast media
protocol. LOAD/PLAY/SEEK/SET_VOLUME carry no audio-offset field; AV sync is
owned entirely by the receiver. `EDIT_TRACKS_INFO` only selects active track IDs
and text-track style. So the only way to shift the audio is to change the media
the receiver plays - by re-timestamping the audio stream before it reaches the
receiver.

## Locked decisions

1. **Constant offset.** One fixed shift, no per-interval or drift correction.
2. **Offset off = unchanged.** With offset = 0, SVT casts to its own receiver
   (`castSvt`) exactly as today: native subtitles, next-episode, DRM.
3. **Offset on switches the cast path.** With offset != 0, that cast goes via
   castmote's default-media-receiver path through a local re-timestamping proxy.
   This trades away SVT's native subtitle/next-episode UI for the offset. DRM
   titles are out of scope on this path (default receiver, no SVT DRM).
4. **Global setting.** The offset is a single stored value (DataStore) applied to
   all SVT casts until changed - matches "konstant skift hela tiden".

## Stream facts (verified 2026-10-17 via ditto resolve)

SVT's ditto HLS for the chromecast profile is **CMAF/fMP4 throughout**:

- Audio is a **separate rendition** - its own media playlist and its own
  `cmaf-audio-*.mp4` segments, listed via `#EXT-X-MEDIA:TYPE=AUDIO` in the
  master. Video, subtitles and init segments are untouched by the feature.
- Each audio segment is `styp + moof(mfhd, traf(tfhd, tfdt, trun)) + mdat`.
- `tfdt` is `version=0` (32-bit `baseMediaDecodeTime`) at a fixed offset inside
  the segment. Segment 1's bmdt = 0.
- Audio `timescale = 48000` (read from the init segment's `mdhd`). So
  `1 ms = 48 ticks`; shift in ticks = `offset_ms * timescale / 1000`.
- Default audio is often **AC-3 5.1**; some titles carry an AAC stereo rendition.

The re-timestamp is therefore an **in-place box patch**: for each audio segment,
write `old_bmdt + offset_ms * timescale/1000` back into `tfdt`. Same byte length,
so no parent box sizes change. (Guard: if a shifted value would exceed 32 bits -
not realistic for VOD lengths - promote `tfdt` to version 1; see Edge cases.)

## Architecture

### Cast path

- **offset == 0:** `CastViewModel.doCastUrl` routes SVT through `castSvt(playId,
  resumeAt)` as today.
- **offset != 0:** resolve via `SvtVideo.resolve(playId)` to get the ditto master
  URL, start the local proxy, and cast
  `http://<wlan-ip>:<port>/master.m3u8?src=<ditto>` to
  `DEFAULT_MEDIA_RECEIVER` via `Payloads.load(..., hlsFmp4 = true)`.
  `Payloads.load` already supports the fMP4 flag.

### The proxy (new component, e.g. `media/AudioSyncProxy.kt`)

A small HTTP/1.1 server bound to the **phone's WLAN interface**
(not 127.0.0.1 - the cast device fetches the URLs over the LAN). WLAN IP via the
existing `CastDiscovery` pattern (`WifiManager` -> `InetAddress`). Random free
port. One server instance, lifecycle tied to the cast session (start when an
offset SVT cast begins, stop on disconnect/stop).

Routes:

1. `GET /master.m3u8?src=<ditto>` - fetch the ditto master, rewrite the audio
   rendition `URI=` to a proxy URL (`/audio.m3u8?src=<audioPlaylistUrl>`); leave
   video/subtitle/I-frame entries pointing straight at Akamai (absolute URLs).
2. `GET /audio.m3u8?src=<url>` - fetch the audio media playlist, resolve its
   relative segment names against its base URL, rewrite each to
   `/seg?src=<absoluteSegmentUrl>`. Pass `#EXT-X-MAP` (init) through the same
   `/seg` route (patcher no-ops on a segment with no `moof`).
3. `GET /seg?src=<url>` - fetch the segment; if it contains a `moof/traf/tfdt`,
   patch `tfdt` by the offset and return; otherwise return bytes unchanged.

Master parsing reuses `HlsProbe`/`HlsFormat`. Everything not on these three
routes never exists - video/subtitles are fetched by the receiver directly from
Akamai.

### Offset patcher (pure function, unit-testable)

`patchTfdt(segment: ByteArray, deltaTicks: Long): ByteArray` - walk top-level
boxes to `moof`, descend `traf` to `tfdt`, read version, add `deltaTicks` to the
decode time, write back in place. Returns the input unchanged if no `tfdt`
(init segments, video). `deltaTicks` is computed once per session from the init
segment's `mdhd` timescale.

## UI

On `ControlScreen`, visible **only when the active cast is SVT**:

- A row labelled "Ljudsynk" with the current value shown explicitly with
  direction, e.g. `Ljud +120 ms (senare)` / `Ljud -80 ms (tidigare)` / `0 ms`.
- `-` / `+` buttons, step **20 ms** (finer than one 40 ms frame at 25 fps).
- Range **±1000 ms**.
- A `Återställ` button -> 0 (back to SVT's own receiver on next cast).

Sign convention: **positive = audio later (delayed)**, negative = audio earlier.
The label always spells out the direction so there is no ambiguity.

Offset is stored in DataStore (global).

### Changing the offset mid-playback

The offset is baked into the stream, so a change requires a **re-LOAD at the
current position**: read `currentTime` from media status, persist the new offset,
re-cast the same video via the proxy with `startSeconds = currentTime`. Crossing
0 -> non-0 also switches receiver (SVT-own -> default); non-0 -> 0 switches back.
Expect a brief re-buffer on each change.

## Edge cases and risks

- **Negative offset near t=0.** Audio cannot start before presentation time 0.
  For "audio earlier", segment 1's shifted bmdt would go negative. Clamp the
  first segment's bmdt to 0 (the player drops the leading fraction). For a
  few-hundred-ms lip-sync fix this is imperceptible. Positive offsets have no
  such issue.
- **AC-3 passthrough on the default receiver.** On the default-receiver path we
  deliver SVT's audio rendition as-is, often AC-3 5.1. It plays only if the cast
  device/TV does AC-3 passthrough; otherwise silence - independent of the offset.
  This is a property of the default path, not something the offset creates, but
  it becomes visible exactly when offset is turned on. Where the master offers an
  AAC stereo audio rendition, the proxy should prefer it. If only AC-3 is present
  and the sink can't decode it, surface this rather than looking broken. **Must
  be validated on Peter's actual cast device as the first real-device test.**
- **HTTP Range requests.** Cast receivers issue `Range` requests for segments.
  Patched segments keep their original length, so ranges stay valid; the proxy
  must materialize the (patched) segment then honour the requested byte range,
  and forward/stream ranges for pass-through routes. Range handling is a key
  implementation detail (drives the HTTP-server choice).
- **Cleartext HTTP to the receiver.** The media URL is plain `http://` on the
  LAN. The default media receiver accepts this in practice (local-cast apps rely
  on it), but confirm on-device. The phone is the server, so Android's own
  cleartext-client policy does not block it.
- **32-bit tfdt overflow.** `48000 * seconds` fits in 32 bits up to ~24 h, so VOD
  is safe. Add a version-1 promotion path only if a real asset needs it.
- **Proxy lifecycle.** Start lazily on the first offset cast; stop and release the
  port on disconnect/stop so no server lingers.

## Testing

- **Unit:** `patchTfdt` against the real sample segment captured in the spike
  (bmdt 0, timescale 48000): +120 ms -> 5760; -80 ms on segment 1 -> clamped 0.
  No-`moof` input returned unchanged. Playlist rewriters: master audio-URI
  rewrite, audio-playlist segment rewrite with relative-to-absolute resolution.
- **Manual (FP5 + real cast device):** cast an SVT title with offset 0 (native
  SVT receiver), then set a non-zero offset and confirm the switch, lip sync, and
  that changing the value re-LOADs at position. Verify AC-3 vs AAC audibility on
  the actual sink.

## Out of scope

Drift/variable-rate correction; DRM titles on the offset path; non-SVT sources;
any audio transcoding (the whole point is a copy-only re-timestamp); altering
SVT's own-receiver path when offset is 0.
