# SVT Play audio sync (constant audio offset) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add a constant audio-offset control to SVT Play casts, shifting the audio earlier/later relative to video by re-timestamping the audio rendition through a local HLS proxy on the default-media-receiver path.

**Architecture:** With offset 0, SVT casts unchanged via its own receiver (`castSvt`). With offset != 0, the cast resolves the ditto master, starts a local HTTP/1.1 proxy bound to the phone's WLAN IP, and casts `http://<wlan-ip>:<port>/master.m3u8` to the default media receiver. The proxy rewrites the master so only the audio rendition routes back through it; each audio segment's `tfdt` box has its `baseMediaDecodeTime` shifted by `offset_ms * timescale/1000`. Video and subtitles are fetched by the receiver straight from the origin.

**Tech Stack:** Kotlin, kotlinx.coroutines, raw `ServerSocket` HTTP/1.1 (no server dependency - matches the hand-rolled codebase), Compose Material3, SharedPreferences (the app's persistence convention), JUnit for the pure units.

**Design reference:** `docs/superpowers/specs/2026-10-17-svt-audio-sync-design.md`

---

## File Structure

New files (all under `app/src/main/java/se/constructions/castmote/media/`):

- `AudioOffset.kt` - pure constants + math: step/range, `sanitize`, `ticksFor`, `format`. Shared by UI and proxy.
- `Mp4Boxes.kt` - pure fMP4 box helpers: `patchTfdt(segment, deltaTicks)`, `readAudioTimescale(init)`.
- `HlsRewrite.kt` - pure playlist rewriters: `rewriteMaster`, `rewriteAudioPlaylist`.
- `LocalAddress.kt` - `wlanIpv4(context)`, extracted from the `CastDiscovery` WLAN-IP pattern.
- `AudioOffsetStore.kt` - SharedPreferences-backed global offset (follows `PrefsHistoryStore`).
- `AudioSyncProxy.kt` - the lifecycle-managed HTTP/1.1 proxy (3 routes + Range).

New file under `app/src/main/java/se/constructions/castmote/ui/`:

- `AudioSyncRow.kt` - the "Ljudsynk" Compose row.

Modified files:

- `ui/CastViewModel.kt` - offset state, proxy lifecycle, the `doCastUrl` SVT branch, re-LOAD on change.
- `ui/ControlScreen.kt` - new params + the row call site.
- `MainActivity.kt` - wire the new params from the ViewModel.

New test files (under `app/src/test/java/se/constructions/castmote/media/`):

- `AudioOffsetTest.kt`, `Mp4BoxesTest.kt`, `HlsRewriteTest.kt`.

---

## Task 1: AudioOffset - pure constants and math

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/media/AudioOffset.kt`
- Test: `app/src/test/java/se/constructions/castmote/media/AudioOffsetTest.kt`

- [ ] **Step 1: Write the failing test**

Create `app/src/test/java/se/constructions/castmote/media/AudioOffsetTest.kt`:

```kotlin
package se.constructions.castmote.media

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioOffsetTest {
    @Test fun sanitizeSnapsToStepAndClampsToRange() {
        assertEquals(120, AudioOffset.sanitize(120))
        assertEquals(120, AudioOffset.sanitize(129))   // snap down to 20-step
        assertEquals(-80, AudioOffset.sanitize(-89))   // truncates toward zero
        assertEquals(1000, AudioOffset.sanitize(5000)) // clamp high
        assertEquals(-1000, AudioOffset.sanitize(-5000)) // clamp low
        assertEquals(0, AudioOffset.sanitize(0))
    }

    @Test fun ticksForUses48kTimescale() {
        assertEquals(5760L, AudioOffset.ticksFor(120, 48000))
        assertEquals(-3840L, AudioOffset.ticksFor(-80, 48000))
        assertEquals(0L, AudioOffset.ticksFor(0, 48000))
    }

    @Test fun formatSpellsOutDirectionInSwedish() {
        assertEquals("Ljud +120 ms (senare)", AudioOffset.format(120))
        assertEquals("Ljud -80 ms (tidigare)", AudioOffset.format(-80))
        assertEquals("0 ms", AudioOffset.format(0))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew testDebugUnitTest --tests "se.constructions.castmote.media.AudioOffsetTest"`
Expected: FAIL - `Unresolved reference: AudioOffset`.

- [ ] **Step 3: Write minimal implementation**

Create `app/src/main/java/se/constructions/castmote/media/AudioOffset.kt`:

```kotlin
package se.constructions.castmote.media

/**
 * Constant audio-sync offset in milliseconds. Positive = audio later (delayed),
 * negative = audio earlier. Shared by the UI control and the re-timestamping proxy.
 */
object AudioOffset {
    /** Button step. 20 ms is finer than one 40 ms frame at 25 fps. */
    const val STEP_MS = 20
    /** Range is +/- this many ms. */
    const val MAX_MS = 1000

    /** Snap to the nearest step toward zero and clamp into range. */
    fun sanitize(ms: Int): Int = (ms / STEP_MS * STEP_MS).coerceIn(-MAX_MS, MAX_MS)

    /** Decode-time shift in media ticks for a given offset and timescale. */
    fun ticksFor(offsetMs: Int, timescale: Int): Long = offsetMs.toLong() * timescale / 1000L

    /** Human label with the direction spelled out, so the sign is never ambiguous. */
    fun format(ms: Int): String = when {
        ms > 0 -> "Ljud +$ms ms (senare)"
        ms < 0 -> "Ljud $ms ms (tidigare)"
        else -> "0 ms"
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew testDebugUnitTest --tests "se.constructions.castmote.media.AudioOffsetTest"`
Expected: PASS (3 tests).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/media/AudioOffset.kt app/src/test/java/se/constructions/castmote/media/AudioOffsetTest.kt
git commit -m "Add AudioOffset constants and offset math for SVT audio sync"
```

---

## Task 2: Mp4Boxes - tfdt patcher and timescale reader

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/media/Mp4Boxes.kt`
- Test: `app/src/test/java/se/constructions/castmote/media/Mp4BoxesTest.kt`

The real SVT audio segment is `styp + moof(mfhd, traf(tfhd, tfdt, trun)) + mdat`, `tfdt` version 0 (32-bit `baseMediaDecodeTime`), init `mdhd` timescale 48000. The test builds a synthetic segment with the same box nesting (no copyrighted media committed).

- [ ] **Step 1: Write the failing test**

Create `app/src/test/java/se/constructions/castmote/media/Mp4BoxesTest.kt`:

```kotlin
package se.constructions.castmote.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class Mp4BoxesTest {

    // ---- helpers that assemble real box bytes ----

    private fun u32(v: Long) = byteArrayOf(
        (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte(),
    )

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        return u32(size.toLong()) + type.toByteArray(Charsets.US_ASCII) + payload
    }

    /** version-0 tfdt: 1 byte version + 3 bytes flags + 4 bytes baseMediaDecodeTime. */
    private fun tfdtV0(bmdt: Long): ByteArray = box("tfdt", byteArrayOf(0, 0, 0, 0) + u32(bmdt))

    private fun audioSegment(bmdt: Long): ByteArray {
        val traf = box("traf", box("tfhd", ByteArray(4)) + tfdtV0(bmdt) + box("trun", ByteArray(4)))
        val moof = box("moof", box("mfhd", ByteArray(8)) + traf)
        return box("styp", "msdh".toByteArray(Charsets.US_ASCII)) + moof + box("mdat", ByteArray(16))
    }

    /** minimal init: moov > trak > mdia > mdhd(version 0, timescale). */
    private fun initSegment(timescale: Long): ByteArray {
        val mdhd = box("mdhd", byteArrayOf(0, 0, 0, 0) + u32(0) + u32(0) + u32(timescale) + u32(0))
        val mdia = box("mdia", mdhd)
        val trak = box("trak", mdia)
        val moov = box("moov", box("mvhd", ByteArray(100)) + trak)
        return box("ftyp", "isom".toByteArray(Charsets.US_ASCII)) + moov
    }

    /** read back the tfdt v0 value for assertions. */
    private fun readBmdt(seg: ByteArray): Long {
        val i = indexOf(seg, "tfdt".toByteArray(Charsets.US_ASCII))
        // type at i, value is 8 bytes after type start (version+flags), read 4 bytes
        var v = 0L
        for (k in 0..3) v = (v shl 8) or (seg[i + 8 + k].toLong() and 0xff)
        return v
    }

    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        outer@ for (s in 0..h.size - n.size) {
            for (j in n.indices) if (h[s + j] != n[j]) continue@outer
            return s
        }
        return -1
    }

    // ---- tests ----

    @Test fun patchShiftsDecodeTimeByDelta() {
        val patched = Mp4Boxes.patchTfdt(audioSegment(1000L), 5760L)
        assertEquals(6760L, readBmdt(patched))
    }

    @Test fun patchClampsFirstSegmentToZeroOnNegativeShift() {
        val patched = Mp4Boxes.patchTfdt(audioSegment(0L), -3840L)
        assertEquals(0L, readBmdt(patched))
    }

    @Test fun patchKeepsSegmentLength() {
        val seg = audioSegment(0L)
        val patched = Mp4Boxes.patchTfdt(seg, 5760L)
        assertEquals(seg.size, patched.size)
    }

    @Test fun patchLeavesSegmentWithoutMoofUnchanged() {
        val noMoof = "not an mp4".toByteArray(Charsets.US_ASCII)
        assertArrayEquals(noMoof, Mp4Boxes.patchTfdt(noMoof, 5760L))
    }

    @Test fun readsTimescaleFromInitMdhd() {
        assertEquals(48000, Mp4Boxes.readAudioTimescale(initSegment(48000L)))
    }

    @Test fun readTimescaleReturnsNullWhenNoMdhd() {
        val noMdhd = "styp".toByteArray(Charsets.US_ASCII)
        assertEquals(null, Mp4Boxes.readAudioTimescale(noMdhd))
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew testDebugUnitTest --tests "se.constructions.castmote.media.Mp4BoxesTest"`
Expected: FAIL - `Unresolved reference: Mp4Boxes`.

- [ ] **Step 3: Write minimal implementation**

Create `app/src/main/java/se/constructions/castmote/media/Mp4Boxes.kt`:

```kotlin
package se.constructions.castmote.media

/**
 * Minimal ISO-BMFF (fMP4/CMAF) box surgery for audio re-timestamping. Pure and testable:
 * no streams, no network. An fMP4 box is `size(4) + type(4) + payload`; `size == 1` means a
 * 64-bit size follows the type, `size == 0` means "to end of file".
 */
object Mp4Boxes {

    private data class Box(val start: Int, val type: String, val headerLen: Int, val end: Int) {
        val contentStart get() = start + headerLen
    }

    /**
     * Shift the audio `tfdt` baseMediaDecodeTime by [deltaTicks], in place on a copy. Clamps the
     * result at 0 (so a negative shift on segment 1, whose bmdt is 0, cannot go negative - the
     * player simply drops the leading fraction). Returns the input unchanged if there is no
     * moof/traf/tfdt (init segments, video). Promotes to a 64-bit write only if the box is
     * already version 1; a VOD-length 32-bit value never overflows.
     */
    fun patchTfdt(segment: ByteArray, deltaTicks: Long): ByteArray {
        val out = segment.copyOf()
        val moof = child(out, 0, out.size, "moof") ?: return out
        val traf = child(out, moof.contentStart, moof.end, "traf") ?: return out
        val tfdt = child(out, traf.contentStart, traf.end, "tfdt") ?: return out
        val version = out[tfdt.start + 8].toInt() and 0xff
        val valueOffset = tfdt.start + 12 // after size(4)+type(4)+version(1)+flags(3)
        if (version == 0) {
            val updated = (readU32(out, valueOffset) + deltaTicks).coerceAtLeast(0)
            writeU32(out, valueOffset, updated)
        } else {
            val updated = (readU64(out, valueOffset) + deltaTicks).coerceAtLeast(0)
            writeU64(out, valueOffset, updated)
        }
        return out
    }

    /** Audio timescale from an init segment's moov>trak>mdia>mdhd, or null if absent. */
    fun readAudioTimescale(init: ByteArray): Int? {
        val moov = child(init, 0, init.size, "moov") ?: return null
        val trak = child(init, moov.contentStart, moov.end, "trak") ?: return null
        val mdia = child(init, trak.contentStart, trak.end, "mdia") ?: return null
        val mdhd = child(init, mdia.contentStart, mdia.end, "mdhd") ?: return null
        val version = init[mdhd.start + 8].toInt() and 0xff
        // v0: creation(4) modification(4) timescale(4); v1: creation(8) modification(8) timescale(4)
        val timescaleOffset = mdhd.start + 12 + if (version == 0) 8 else 16
        if (timescaleOffset + 4 > init.size) return null
        return readU32(init, timescaleOffset).toInt()
    }

    /** First child box of [type] in the byte range [start, end). */
    private fun child(b: ByteArray, start: Int, end: Int, type: String): Box? {
        var i = start
        while (i + 8 <= end) {
            var size = readU32(b, i)
            var headerLen = 8
            if (size == 1L) {
                if (i + 16 > end) return null
                size = readU64(b, i + 8); headerLen = 16
            } else if (size == 0L) {
                size = (end - i).toLong()
            }
            if (size < headerLen) return null
            val boxEnd = (i + size).toInt()
            if (boxEnd > end) return null
            val t = String(b, i + 4, 4, Charsets.US_ASCII)
            if (t == type) return Box(i, t, headerLen, boxEnd)
            i = boxEnd
        }
        return null
    }

    private fun readU32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xff) shl 24) or ((b[o + 1].toLong() and 0xff) shl 16) or
            ((b[o + 2].toLong() and 0xff) shl 8) or (b[o + 3].toLong() and 0xff)

    private fun readU64(b: ByteArray, o: Int): Long {
        var v = 0L
        for (k in 0..7) v = (v shl 8) or (b[o + k].toLong() and 0xff)
        return v
    }

    private fun writeU32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }

    private fun writeU64(b: ByteArray, o: Int, v: Long) {
        for (k in 0..7) b[o + k] = (v ushr (56 - 8 * k)).toByte()
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew testDebugUnitTest --tests "se.constructions.castmote.media.Mp4BoxesTest"`
Expected: PASS (6 tests).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/media/Mp4Boxes.kt app/src/test/java/se/constructions/castmote/media/Mp4BoxesTest.kt
git commit -m "Add fMP4 tfdt patcher and timescale reader for audio sync"
```

---

## Task 3: HlsRewrite - master and audio-playlist rewriting

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/media/HlsRewrite.kt`
- Test: `app/src/test/java/se/constructions/castmote/media/HlsRewriteTest.kt`

The master rewrite sends only the audio rendition back through the proxy; video, subtitles and I-frame playlists are absolutized to the origin so the receiver fetches them directly (they would otherwise resolve against the proxy's master URL and 404). The audio-playlist rewrite routes every segment and the init map through `/seg`.

- [ ] **Step 1: Write the failing test**

Create `app/src/test/java/se/constructions/castmote/media/HlsRewriteTest.kt`:

```kotlin
package se.constructions.castmote.media

import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLEncoder

class HlsRewriteTest {

    private val base = "https://cdn.example.com/a/b/master.m3u8"
    private val proxy = "http://192.168.4.20:5000"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    @Test fun masterRoutesAudioThroughProxyAndAbsolutizesVideo() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Svenska",DEFAULT=YES,URI="audio/main.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000,AUDIO="aud"
            video/720.m3u8
        """.trimIndent()

        val out = HlsRewrite.rewriteMaster(master, base, proxy)

        // Audio rendition now points at the proxy with the absolute origin URL as src.
        val audioAbs = "https://cdn.example.com/a/b/audio/main.m3u8"
        assertTrue(out.contains("""URI="$proxy/audio.m3u8?src=${enc(audioAbs)}""""))
        // Video variant is absolutized to the origin, not left relative.
        assertTrue(out.contains("https://cdn.example.com/a/b/video/720.m3u8"))
        assertTrue(!out.contains("\nvideo/720.m3u8"))
    }

    @Test fun masterAbsolutizesSubtitleRenditions() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="sub",NAME="Svenska",URI="subs/sv.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=3000000
            video/720.m3u8
        """.trimIndent()

        val out = HlsRewrite.rewriteMaster(master, base, proxy)

        assertTrue(out.contains("""URI="https://cdn.example.com/a/b/subs/sv.m3u8""""))
        assertTrue(!out.contains("$proxy/audio.m3u8")) // subtitles must not route through the proxy
    }

    @Test fun audioPlaylistRoutesSegmentsAndMapThroughSeg() {
        val audioBase = "https://cdn.example.com/a/b/audio/main.m3u8"
        val playlist = """
            #EXTM3U
            #EXT-X-MAP:URI="cmaf-audio-init.mp4"
            #EXTINF:6.0,
            cmaf-audio-1.mp4
            #EXTINF:6.0,
            cmaf-audio-2.mp4
            #EXT-X-ENDLIST
        """.trimIndent()

        val out = HlsRewrite.rewriteAudioPlaylist(playlist, audioBase, proxy)

        val initAbs = "https://cdn.example.com/a/b/audio/cmaf-audio-init.mp4"
        val seg1Abs = "https://cdn.example.com/a/b/audio/cmaf-audio-1.mp4"
        assertTrue(out.contains("""#EXT-X-MAP:URI="$proxy/seg?src=${enc(initAbs)}""""))
        assertTrue(out.contains("$proxy/seg?src=${enc(seg1Abs)}"))
        assertTrue(out.contains("#EXTINF:6.0,")) // tags preserved
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew testDebugUnitTest --tests "se.constructions.castmote.media.HlsRewriteTest"`
Expected: FAIL - `Unresolved reference: HlsRewrite`.

- [ ] **Step 3: Write minimal implementation**

Create `app/src/main/java/se/constructions/castmote/media/HlsRewrite.kt`:

```kotlin
package se.constructions.castmote.media

import se.constructions.castmote.resolver.HlsFormat
import java.net.URLEncoder

/**
 * Pure HLS text rewriting for the audio-sync proxy. The master is rewritten so only the audio
 * rendition routes back through the proxy (where its segments get re-timestamped); everything
 * else is absolutized to the origin so the cast device fetches it directly. The audio media
 * playlist is rewritten so every segment and the init map route through the proxy's /seg.
 */
object HlsRewrite {

    private val uriAttr = Regex("""URI="([^"]*)"""")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun absolutize(baseUrl: String, ref: String) = HlsFormat.resolve(baseUrl, ref)

    /** [proxyBase] is e.g. `http://192.168.4.20:5000` (no trailing slash). */
    fun rewriteMaster(text: String, baseUrl: String, proxyBase: String): String =
        text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#EXT-X-MEDIA:", ignoreCase = true) &&
                    trimmed.contains("TYPE=AUDIO", ignoreCase = true) ->
                    replaceUri(line) { ref ->
                        "$proxyBase/audio.m3u8?src=${enc(absolutize(baseUrl, ref))}"
                    }
                trimmed.startsWith("#EXT-X-MEDIA:", ignoreCase = true) ||
                    trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF:", ignoreCase = true) ->
                    replaceUri(line) { ref -> absolutize(baseUrl, ref) }
                trimmed.isNotEmpty() && !trimmed.startsWith("#") ->
                    absolutize(baseUrl, trimmed) // a variant-playlist reference
                else -> line
            }
        }

    fun rewriteAudioPlaylist(text: String, baseUrl: String, proxyBase: String): String =
        text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.startsWith("#EXT-X-MAP:", ignoreCase = true) ->
                    replaceUri(line) { ref -> "$proxyBase/seg?src=${enc(absolutize(baseUrl, ref))}" }
                trimmed.isNotEmpty() && !trimmed.startsWith("#") ->
                    "$proxyBase/seg?src=${enc(absolutize(baseUrl, trimmed))}"
                else -> line
            }
        }

    private fun replaceUri(line: String, transform: (String) -> String): String =
        uriAttr.replace(line) { m -> """URI="${transform(m.groupValues[1])}"""" }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `./gradlew testDebugUnitTest --tests "se.constructions.castmote.media.HlsRewriteTest"`
Expected: PASS (3 tests).

- [ ] **Step 5: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/media/HlsRewrite.kt app/src/test/java/se/constructions/castmote/media/HlsRewriteTest.kt
git commit -m "Add HLS master/audio playlist rewriting for audio-sync proxy"
```

---

## Task 4: LocalAddress - WLAN IPv4 helper

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/media/LocalAddress.kt`

This mirrors the little-endian `WifiManager.connectionInfo.ipAddress` decode already used in `CastDiscovery.kt:33-36`. No unit test (it needs an Android `Context`/`WifiManager`); it is build-verified and exercised on-device.

- [ ] **Step 1: Write the implementation**

Create `app/src/main/java/se/constructions/castmote/media/LocalAddress.kt`:

```kotlin
package se.constructions.castmote.media

import android.content.Context
import android.net.wifi.WifiManager

/**
 * The phone's current WLAN IPv4 as dotted-quad, or null if not on Wi-Fi. The cast device fetches
 * the proxy URLs over the LAN, so the proxy must advertise this address (never 127.0.0.1). Decode
 * matches CastDiscovery: WifiManager reports the address little-endian in a host int.
 */
fun wlanIpv4(context: Context): String? {
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
    @Suppress("DEPRECATION")
    val ip = wifi.connectionInfo?.ipAddress ?: return null
    if (ip == 0) return null
    return "%d.%d.%d.%d".format(ip and 0xff, (ip shr 8) and 0xff, (ip shr 16) and 0xff, (ip shr 24) and 0xff)
}
```

- [ ] **Step 2: Verify it compiles**

Run: `./gradlew compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/media/LocalAddress.kt
git commit -m "Add WLAN IPv4 helper for the audio-sync proxy bind address"
```

---

## Task 5: AudioOffsetStore - persisted global offset

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/media/AudioOffsetStore.kt`

Follows the `PrefsHistoryStore` pattern (`CastHistory.kt:27-34`): app-private SharedPreferences, one key. The stored value is always passed through `AudioOffset.sanitize`. No unit test (SharedPreferences needs Android); build-verified and exercised on-device.

- [ ] **Step 1: Write the implementation**

Create `app/src/main/java/se/constructions/castmote/media/AudioOffsetStore.kt`:

```kotlin
package se.constructions.castmote.media

import android.content.Context

/** App-private persisted global SVT audio offset (ms). Matches "konstant skift hela tiden". */
class AudioOffsetStore(context: Context) {
    private val prefs =
        context.applicationContext.getSharedPreferences("castmote_audio_sync", Context.MODE_PRIVATE)

    fun offsetMs(): Int = AudioOffset.sanitize(prefs.getInt(KEY, 0))

    fun setOffsetMs(ms: Int): Int {
        val value = AudioOffset.sanitize(ms)
        prefs.edit().putInt(KEY, value).apply()
        return value
    }

    private companion object { const val KEY = "offset_ms" }
}
```

- [ ] **Step 2: Verify it compiles**

Run: `./gradlew compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/media/AudioOffsetStore.kt
git commit -m "Add persisted global audio-offset store"
```

---

## Task 6: AudioSyncProxy - local HTTP/1.1 re-timestamping server

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/media/AudioSyncProxy.kt`

A raw `ServerSocket` bound to the WLAN IP on a random free port. `start` resolves the audio timescale once (master -> audio playlist -> EXT-X-MAP init; falls back to 48000), computes `deltaTicks`, and returns the master URL to cast. Three routes: `/master.m3u8`, `/audio.m3u8?src=`, `/seg?src=`. Segments are fetched whole, patched, then sliced to honour any `Range` header. No unit test (sockets + network); verified by the build and the on-device manual test in Task 10.

- [ ] **Step 1: Write the implementation**

Create `app/src/main/java/se/constructions/castmote/media/AudioSyncProxy.kt`:

```kotlin
package se.constructions.castmote.media

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.constructions.castmote.resolver.HlsFormat
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder

/**
 * Local re-timestamping HLS proxy for SVT audio sync. Lifecycle is tied to the cast session:
 * [start] on the first offset cast, [stop] on disconnect/stop or when switching back to offset 0.
 * Only the audio rendition flows through it; video and subtitles are fetched by the cast device
 * directly from the origin (the master rewrite absolutizes them).
 */
class AudioSyncProxy(private val context: Context) {

    private var server: ServerSocket? = null
    private var scope: CoroutineScope? = null

    @Volatile private var masterUrl: String = ""
    @Volatile private var deltaTicks: Long = 0

    /** Starts the server and returns the master URL to cast, e.g. http://192.168.4.20:5000/master.m3u8 */
    suspend fun start(dittoMasterUrl: String, offsetMs: Int): String = withContext(Dispatchers.IO) {
        stop()
        val ip = wlanIpv4(context) ?: error("No WLAN address - not on Wi-Fi")
        val timescale = resolveTimescale(dittoMasterUrl) ?: 48000
        deltaTicks = AudioOffset.ticksFor(offsetMs, timescale)
        masterUrl = dittoMasterUrl
        val socket = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName(ip), 0)) }
        server = socket
        val base = "http://$ip:${socket.localPort}"
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (e: Exception) { break }
                s.launch { runCatching { handle(client, base) }.onFailure { Log.w("AudioSyncProxy", "conn", it) } }
            }
        }
        Log.i("AudioSyncProxy", "started $base deltaTicks=$deltaTicks timescale=$timescale")
        "$base/master.m3u8"
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
        scope?.cancel()
        scope = null
    }

    // ---- timescale resolution (once, at start) ----

    private fun resolveTimescale(dittoMaster: String): Int? {
        val master = fetchText(dittoMaster) ?: return null
        val audioUri = audioRenditionUri(master) ?: return null
        val audioPlaylistUrl = HlsFormat.resolve(dittoMaster, audioUri)
        val audioPlaylist = fetchText(audioPlaylistUrl) ?: return null
        val mapUri = mapUri(audioPlaylist) ?: return null
        val initUrl = HlsFormat.resolve(audioPlaylistUrl, mapUri)
        val initBytes = fetchBytes(initUrl) ?: return null
        return Mp4Boxes.readAudioTimescale(initBytes)
    }

    private fun audioRenditionUri(master: String): String? = master.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("#EXT-X-MEDIA:", true) && it.contains("TYPE=AUDIO", true) }
        ?.let { Regex("""URI="([^"]*)"""").find(it)?.groupValues?.get(1) }

    private fun mapUri(playlist: String): String? = playlist.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("#EXT-X-MAP:", true) }
        ?.let { Regex("""URI="([^"]*)"""").find(it)?.groupValues?.get(1) }

    // ---- request handling ----

    private fun handle(client: Socket, base: String) {
        client.use { sock ->
            val input = sock.getInputStream().bufferedReader()
            val requestLine = input.readLine() ?: return
            val path = requestLine.split(' ').getOrNull(1) ?: return
            var rangeHeader: String? = null
            while (true) {
                val h = input.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", true)) rangeHeader = h.substringAfter(':').trim()
            }
            val out = BufferedOutputStream(sock.getOutputStream())
            when {
                path.startsWith("/master.m3u8") -> {
                    val body = fetchText(masterUrl)?.let { HlsRewrite.rewriteMaster(it, masterUrl, base) }
                    writeText(out, body)
                }
                path.startsWith("/audio.m3u8") -> {
                    val src = queryParam(path, "src")
                    val body = src?.let { fetchText(it) }?.let { HlsRewrite.rewriteAudioPlaylist(it, src, base) }
                    writeText(out, body)
                }
                path.startsWith("/seg") -> {
                    val src = queryParam(path, "src")
                    val full = src?.let { fetchBytes(it) }?.let { Mp4Boxes.patchTfdt(it, deltaTicks) }
                    writeSegment(out, full, rangeHeader)
                }
                else -> writeStatus(out, "404 Not Found")
            }
            out.flush()
        }
    }

    private fun queryParam(path: String, name: String): String? {
        val q = path.substringAfter('?', "")
        val raw = q.split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=') ?: return null
        return URLDecoder.decode(raw, "UTF-8")
    }

    private fun writeText(out: OutputStream, body: String?) {
        if (body == null) { writeStatus(out, "502 Bad Gateway"); return }
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/vnd.apple.mpegurl\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
        )
        out.write(bytes)
    }

    /** Serves the patched segment, honouring a single `bytes=start-end` range if present. */
    private fun writeSegment(out: OutputStream, full: ByteArray?, rangeHeader: String?) {
        if (full == null) { writeStatus(out, "502 Bad Gateway"); return }
        val total = full.size
        val range = rangeHeader?.removePrefix("bytes=")?.split('-')
        if (range != null && range.size == 2) {
            val start = range[0].toIntOrNull() ?: 0
            val end = range[1].toIntOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
            if (start in 0..end) {
                val len = end - start + 1
                out.write(
                    ("HTTP/1.1 206 Partial Content\r\n" +
                        "Content-Type: video/mp4\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Content-Range: bytes $start-$end/$total\r\n" +
                        "Content-Length: $len\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                out.write(full, start, len)
                return
            }
        }
        out.write(
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: video/mp4\r\n" +
                "Accept-Ranges: bytes\r\n" +
                "Content-Length: $total\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
        )
        out.write(full)
    }

    private fun writeStatus(out: OutputStream, status: String) {
        out.write(("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
    }

    // ---- upstream fetch ----

    private fun fetchText(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 10_000
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
    }.getOrNull()

    private fun fetchBytes(url: String): ByteArray? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 10_000
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } finally { conn.disconnect() }
    }.getOrNull()
}
```

- [ ] **Step 2: Verify it compiles**

Run: `./gradlew compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/media/AudioSyncProxy.kt
git commit -m "Add local re-timestamping HLS proxy for SVT audio sync"
```

---

## Task 7: CastViewModel - offset state, proxy lifecycle, cast branch

**Files:**
- Modify: `app/src/main/java/se/constructions/castmote/ui/CastViewModel.kt`

Add the offset store + proxy, expose state and actions, branch the SVT path in `doCastUrl`, stop the proxy on disconnect, and re-LOAD at the current position when the offset changes.

- [ ] **Step 1: Add imports**

In `CastViewModel.kt`, add to the import block (near the existing `se.constructions.castmote.*` imports, e.g. after `import se.constructions.castmote.controller.ReceiverStatus` at line 17):

```kotlin
import se.constructions.castmote.browser.StreamKind
import se.constructions.castmote.media.AudioOffset
import se.constructions.castmote.media.AudioOffsetStore
import se.constructions.castmote.media.AudioSyncProxy
```

- [ ] **Step 2: Add fields and public state**

In `CastViewModel.kt`, right after the history fields (after line 101 `private val _history = MutableStateFlow(castHistory.entries())`), add:

```kotlin
    private val audioOffsetStore = AudioOffsetStore(app)
    private val audioSyncProxy = AudioSyncProxy(app)

    private val _audioOffsetMs = MutableStateFlow(audioOffsetStore.offsetMs())
    val audioOffsetMs: StateFlow<Int> = _audioOffsetMs.asStateFlow()

    // The Ljudsynk control is shown only while an SVT title is the active cast.
    private val _audioSyncVisible = MutableStateFlow(false)
    val audioSyncVisible: StateFlow<Boolean> = _audioSyncVisible.asStateFlow()
```

- [ ] **Step 3: Replace the SVT branch in `doCastUrl`**

In `CastViewModel.kt`, replace the whole SVT block (lines 356-373, from `private suspend fun doCastUrl(...)` through the closing `}` of the `SvtVideo.parsePlayId(url)?.let { ... }`) with:

```kotlin
    private suspend fun doCastUrl(url: String, resumeAt: Int? = null) {
        // SVT: offset 0 -> SVT's own app (subtitles / next-episode / DRM). Offset != 0 -> default
        // receiver via the local re-timestamping proxy (DRM-free, no SVT native UI). Either SVT
        // attempt falls through to the yt-dlp default path if its interop breaks.
        SvtVideo.parsePlayId(url)?.let { playId ->
            _audioSyncVisible.value = true
            val offset = audioOffsetStore.offsetMs()
            if (offset != 0) {
                android.util.Log.i("CastmoteYT", "SVT proxy attempt: playId=$playId offset=${offset}ms resumeAt=$resumeAt")
                _castStatus.value = CastStatus.Resolving
                try {
                    val resolved = SvtVideo.resolve(playId)
                    val masterUrl = audioSyncProxy.start(resolved.dittoUrl, offset)
                    castWithReconnect {
                        it.castUrl(masterUrl, StreamKind.HLS.contentType, resolved.title, resumeAt ?: 0, false, true)
                    }
                    recordHistory(url, resolved.title)
                    startedCastUrl = url
                    _castStatus.value = CastStatus.Idle
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("CastmoteYT", "SVT proxy cast failed (${e.javaClass.simpleName}: ${e.message}); native SVT")
                    audioSyncProxy.stop()
                }
            }
            android.util.Log.i("CastmoteYT", "native SVT attempt: playId=$playId resumeAt=$resumeAt url=$url")
            _castStatus.value = CastStatus.Resolving
            try {
                audioSyncProxy.stop() // no stale proxy on the native path
                castWithReconnect { it.castSvt(playId, resumeAt ?: 0) }
                recordHistory(url, null)
                startedCastUrl = url
                _castStatus.value = CastStatus.Idle
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("CastmoteYT", "native SVT cast failed (${e.javaClass.simpleName}: ${e.message}); using default receiver")
            }
        } ?: run { _audioSyncVisible.value = false }
```

Note: this replaces the `private suspend fun doCastUrl` signature line and the SVT `let` block only. The YouTube block and the rest of the method (from `if (YouTubeUrl.isYouTubeUrl(url)) {` onward) stay exactly as they are.

- [ ] **Step 4: Stop the proxy on disconnect**

In `CastViewModel.kt`, find `disconnect()` (around line 298, the body containing `controller?.disconnect()` / `controller = null`). Add `audioSyncProxy.stop()` as the first line of that function body:

```kotlin
        audioSyncProxy.stop()
        controller?.disconnect()
        controller = null
```

(Keep the remaining existing lines of `disconnect()` unchanged.)

- [ ] **Step 5: Add offset actions and the re-LOAD helper**

In `CastViewModel.kt`, add these functions right after `signOutYouTube()` (after line 496 `}`):

```kotlin
    /** Nudge the global audio offset by [deltaMs] (snapped/clamped), then re-LOAD if SVT is active. */
    fun nudgeAudioOffset(deltaMs: Int) {
        val updated = audioOffsetStore.setOffsetMs(_audioOffsetMs.value + deltaMs)
        _audioOffsetMs.value = updated
        reloadForOffsetChange()
    }

    /** Back to 0 (SVT's own receiver on the next/re-cast). */
    fun resetAudioOffset() {
        _audioOffsetMs.value = audioOffsetStore.setOffsetMs(0)
        reloadForOffsetChange()
    }

    // An offset change is baked into the stream, so apply it by re-LOADing the current SVT title at
    // its current position. Crossing 0 also switches receiver (own <-> default). No-op off SVT.
    private fun reloadForOffsetChange() {
        if (_connected.value == null) return
        val media = _media.value ?: return
        val url = resumeUrlFor(_receiver.value, media) ?: startedCastUrl ?: return
        if (SvtVideo.parsePlayId(url) == null) return
        launchCast(url, media.currentTime.toInt())
    }
```

- [ ] **Step 6: Verify it compiles**

Run: `./gradlew compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 7: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/ui/CastViewModel.kt
git commit -m "Route offset SVT casts through the audio-sync proxy and re-LOAD on change"
```

---

## Task 8: AudioSyncRow - the Ljudsynk Compose control

**Files:**
- Create: `app/src/main/java/se/constructions/castmote/ui/AudioSyncRow.kt`

A self-contained composable: current value via `AudioOffset.format`, `-`/`+` buttons (disabled at the range ends), and a `Återställ` button. It calls back with the step delta; the ViewModel owns clamping and the re-LOAD.

- [ ] **Step 1: Write the implementation**

Create `app/src/main/java/se/constructions/castmote/ui/AudioSyncRow.kt`:

```kotlin
package se.constructions.castmote.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import se.constructions.castmote.media.AudioOffset

/**
 * SVT audio-sync control. Shows the current offset with its direction spelled out, and nudges it
 * by one [AudioOffset.STEP_MS] step per tap. Shown only while an SVT title is the active cast.
 */
@Composable
fun AudioSyncRow(
    offsetMs: Int,
    onNudge: (Int) -> Unit,
    onReset: () -> Unit,
) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Ljudsynk", style = MaterialTheme.typography.titleMedium)
            Text(
                AudioOffset.format(offsetMs),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FilledTonalIconButton(
                    onClick = { onNudge(-AudioOffset.STEP_MS) },
                    enabled = offsetMs > -AudioOffset.MAX_MS,
                ) { Icon(Icons.Default.Remove, contentDescription = "Ljud tidigare") }
                FilledTonalIconButton(
                    onClick = { onNudge(AudioOffset.STEP_MS) },
                    enabled = offsetMs < AudioOffset.MAX_MS,
                ) { Icon(Icons.Default.Add, contentDescription = "Ljud senare") }
                TextButton(onClick = onReset, enabled = offsetMs != 0) { Text("Återställ") }
            }
        }
    }
}
```

- [ ] **Step 2: Verify it compiles**

Run: `./gradlew compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/ui/AudioSyncRow.kt
git commit -m "Add Ljudsynk audio-offset control composable"
```

---

## Task 9: Wire the row into ControlScreen and MainActivity

**Files:**
- Modify: `app/src/main/java/se/constructions/castmote/ui/ControlScreen.kt`
- Modify: `app/src/main/java/se/constructions/castmote/MainActivity.kt`

- [ ] **Step 1: Add parameters to `ControlScreen`**

In `ControlScreen.kt`, add three parameters to the `ControlScreen(...)` signature, right before `prefillUrl: String? = null,` (currently line 95):

```kotlin
    audioOffsetMs: Int = 0,
    audioSyncVisible: Boolean = false,
    onAudioNudge: (Int) -> Unit = {},
    onAudioReset: () -> Unit = {},
```

- [ ] **Step 2: Insert the row after the volume section**

In `ControlScreen.kt`, immediately after the Volume `Row { ... }` block closes and before the `HorizontalDivider()` that precedes "Cast something" (currently line 227), insert:

```kotlin
        if (audioSyncVisible) {
            AudioSyncRow(offsetMs = audioOffsetMs, onNudge = onAudioNudge, onReset = onAudioReset)
        }

```

- [ ] **Step 3: Pass the new params from MainActivity**

In `MainActivity.kt`, add the collected state near the other `collectAsStateWithLifecycle()` lines (after line 80 `val pendingUrl by vm.pendingUrl.collectAsStateWithLifecycle()`):

```kotlin
                    val audioOffsetMs by vm.audioOffsetMs.collectAsStateWithLifecycle()
                    val audioSyncVisible by vm.audioSyncVisible.collectAsStateWithLifecycle()
```

Then in the `ControlScreen(...)` call, add these arguments right before `prefillUrl = pendingUrl,` (currently line 152):

```kotlin
                                        audioOffsetMs = audioOffsetMs,
                                        audioSyncVisible = audioSyncVisible,
                                        onAudioNudge = vm::nudgeAudioOffset,
                                        onAudioReset = vm::resetAudioOffset,
```

- [ ] **Step 4: Verify it compiles**

Run: `./gradlew compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

- [ ] **Step 5: Run the full unit suite**

Run: `./gradlew testDebugUnitTest`
Expected: PASS (AudioOffset, Mp4Boxes, HlsRewrite plus any existing tests).

- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/se/constructions/castmote/ui/ControlScreen.kt app/src/main/java/se/constructions/castmote/MainActivity.kt
git commit -m "Show the Ljudsynk control on SVT casts"
```

---

## Task 10: Build, install on the FP5, and validate in prod

**Files:** none (manual, on-device - matches the spec's "Manual (FP5 + real cast device)" section).

The FP5 (`192.168.4.69:38091`) is the authorized install target; this is an ordinary `adb install`, not a flash/root.

- [ ] **Step 1: Assemble the debug APK**

Run: `./gradlew assembleDebug`
Expected: BUILD SUCCESSFUL; APK at `app/build/outputs/apk/debug/app-debug.apk`.

- [ ] **Step 2: Install on the FP5**

Run:
```bash
adb connect 192.168.4.69:38091
adb -s 192.168.4.69:38091 install -r app/build/outputs/apk/debug/app-debug.apk
```
Expected: `Success`.

- [ ] **Step 3: Validate offset 0 (native path unchanged)**

With the offset at `0 ms`, cast an SVT title. Confirm it launches SVT's own receiver (native subtitles / next-episode) exactly as before, and that the Ljudsynk row is visible.

- [ ] **Step 4: Validate a non-zero offset (proxy path)**

Set e.g. `Ljud +120 ms (senare)`. Confirm the cast switches to the default receiver and plays, lip sync shifts in the expected direction, and that nudging the value re-LOADs at the current position. Then try a negative offset.

- [ ] **Step 5: Validate audibility (AC-3 vs AAC) on Peter's actual sink**

Confirm audio is actually audible on the proxy path. If a title's only audio rendition is AC-3 5.1 and the sink can't passthrough, note it - this is a property of the default-receiver path, independent of the offset (spec: Edge cases). Report findings to Peter.

- [ ] **Step 6: Report**

Summarize for Peter in Swedish: what works, lip-sync direction correctness, any AC-3 audibility caveat, and whether to keep iterating.

---

## Self-Review (completed during planning)

- **Spec coverage:** constant offset (Task 1/5), offset-0-unchanged branch (Task 7 Step 3), offset!=0 proxy path (Task 7 + Task 6), global DataStore-equivalent persistence via SharedPreferences per the codebase convention (Task 5), stream facts / tfdt patch (Task 2), master+audio rewriting with video/subs absolutized (Task 3), WLAN-IP bind (Task 4/6), 3 proxy routes + Range (Task 6), UI row +/-1000 ms @ 20 ms with direction spelled out + Återställ, SVT-only visibility (Tasks 8/9), re-LOAD at position on change (Task 7 Step 5), negative-offset clamp (Task 2 `coerceAtLeast(0)`), 32-bit/overflow note and v1 path (Task 2), proxy lifecycle start/stop (Task 6 + Task 7 Steps 3/4), AC-3 validation (Task 10 Step 5), cleartext/http served by the phone (Task 6). All spec sections map to a task.
- **Persistence deviation (intentional):** spec says "DataStore"; the app has no DataStore and persists via SharedPreferences stores (`PrefsHistoryStore` etc.). Task 5 follows that existing pattern - same global-single-value semantics.
- **Proxy master URL (intentional simplification):** spec sketched `/master.m3u8?src=<ditto>`; the proxy holds the ditto URL internally, so the cast URL is just `/master.m3u8`. Same behaviour, one less round-trip of the full ditto URL through the query string.
- **Placeholder scan:** no TBD/TODO; every code step is complete.
- **Type consistency:** `AudioOffset.{STEP_MS,MAX_MS,sanitize,ticksFor,format}`, `Mp4Boxes.{patchTfdt,readAudioTimescale}`, `HlsRewrite.{rewriteMaster,rewriteAudioPlaylist}`, `wlanIpv4`, `AudioOffsetStore.{offsetMs,setOffsetMs}`, `AudioSyncProxy.{start,stop}`, `AudioSyncRow(offsetMs,onNudge,onReset)`, VM `{audioOffsetMs,audioSyncVisible,nudgeAudioOffset,resetAudioOffset}` - names are consistent across tasks and call sites.
