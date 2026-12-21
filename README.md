# Plex Seek Patches

Patches for Plex on Android / Android TV (`com.plexapp.android`), for use with
[Morphe](https://morphe.software). Not affiliated with Plex or with the Morphe project.

[![Add to Morphe](.github/assets/add-to-morphe.svg)](https://morphe.software/add-source?github=hartmanfrost/plex-seek-patches&name=Plex%20Seek%20Patches&app=com.plexapp.android)

Developed against Plex **2026.23.1** (versionCode 971050610) and updated for **2026.24.1**
(versionCode 971050679), the React Native build with the `tv.plex.video` (legacy) and
`tv.plex.video.next` players. Other versions are offered as experimental: every patch fails with
a message instead of guessing when the code it looks for has changed.

## How Plex buffers

```
network -> DataSource -> [8 KiB transfer buffer] -> native CacheSource ring -> FFmpeg demuxer
        -> ExoPlayer sample queues (LoadControl) -> decoders
```

- **CacheSource** (`libPlexVideoNext.so`, thread `Plex.Cache`) is a ring of container bytes.
  Its worker reads from the network as fast as it can until the ring is full, so read-ahead is
  limited only by the ring size. Sizes come from a table of three tiers; Java picks the tier
  from the memory class of the device.
- **LoadControl** limits the sample queues by bytes: 120 s of media, at most 20 % of the memory
  class and 140 MiB. It keeps no back buffer.

## Patch: Faster seek buffering

| What | Plex 2026.23.1 | Patched default | Option |
|------|----------------|-----------------|--------|
| Media buffered before playback starts after a seek | 2500 ms | 500 ms | `startBufferMs` |
| Media buffered to resume after a stall | 5000 ms | 3000 ms | `rebufferMs` |
| Cache prefill the first read waits for after a seek (up to 2 s) | 15 / 8 / 4 MiB | 1 MiB | `seekPrefillMb` |
| Read-ahead cache size (large / medium / small tier) | 50 / 32 / 20 MiB | 192 / 96 / 50 MiB | `demuxCacheMb` |
| Part of the cache kept behind the position | 30 % | 40 % | `demuxCacheBackPercent` |
| Cache tier chosen from | memory class | free memory | `ramReserveMb`, `ramSharePercent` |
| Sample queue budget | 120 s, <= 140 MiB, <= 20 % of memory class | 180 s, <= 384 MiB, <= half the free heap, <= free memory budget | `targetSeconds`, `maxSampleBufferMb` |
| Back buffer of the sample queues | none | 60 s at most, never more bytes than ahead (see below) | `backBufferSeconds` |
| Network to demuxer transfer size | 8 KiB | 256 KiB | `ioChunkKb` |

### Memory budget

Both buffers share one budget, read when playback starts:

```
budget = (MemAvailable from /proc/meminfo - ramReserveMb) * ramSharePercent
```

- The cache tier is the largest whose ring fits 1.5 times into the budget. With the defaults
  that is 192 MiB above ~980 MiB free, 96 MiB above ~690 MiB, else 50 MiB.
- The sample queues get what is left after the ring, within their own limits.
- Plex's reaction to memory pressure is unchanged: `onTrimMemory` still shrinks the ring to a
  smaller tier while playing.

The decisions are logged: `adb logcat -s System.out | grep PlexSeek`.

### Back buffer

`backBufferSeconds` (default 60) keeps already played media in the sample queues, so a jump back
inside it needs no new read. The rule: the back buffer never holds more bytes, or more seconds,
than the sample queues hold ahead of the playback position; when it would, its oldest part is
dropped. 0 leaves Plex's load control exactly as it is (`getBackBufferDurationUs` returns 0 and
`retainBackBufferFromKeyframe` false, and none of the hooks below is added).

Why the rule:

- ExoPlayer asks for the back buffer once, when the player is built, and then drops played
  samples by time only. The patch answers with a third of the sample queue budget of that moment at
  the bitrate the load control knows, at most `backBufferSeconds`. That bitrate is the film's
  average, or 10 Mbit/s if the player is built before it is known, which allows a back buffer 3.5
  times longer than at 35 Mbit/s. In a busy scene the same seconds are many more bytes, and
  the back buffer counts against the same byte target as the media ahead. A target that Plex
  halves after a memory warning leaves even less room.
- Plex's load control stops loading at the target and starts again only when the allocated bytes
  fall to about 0.75 of it. If the played bytes alone stay above that point, loading stays off
  while the media ahead is used up. media3 drops the back buffer only with less than 500 ms
  buffered, and that duration includes what already sits in the decoders and the audio sink (about
  0.5 s for 4K), so playback can stop for good, with no error and no log line. The 60 s back buffer
  of earlier releases allowed that.
- **Not verified on a device**: whether this is what stopped the two playbacks seen on a Google
  TV Streamer. Plex's own log of the load control never reaches logcat (see "Player log to
  logcat"), and the simulation below does not reproduce those two stalls from their measured
  bitrates. Its freezes of the old release also depend on the assumed decoder depth (more than
  500 ms).
- With the rule, the allocated bytes are at most twice the bytes ahead (plus 2 MiB and a 64 KiB
  segment per queue, see the floor below). While the load control refuses, more than about 0.375
  of the target is therefore queued ahead, and loading starts again with at least that much left:
  61 MiB with a 164 MiB target, 15 s at 35 Mbit/s, 4 s at 128 Mbit/s. Without a back buffer it
  starts with 0.75 of the target ahead. At a steady bitrate the rule never bites: at 35 Mbit/s with
  a 164 MiB target the back buffer stays at its full 12.7 s, at 64 Mbit/s at its full 6.9 s.

How: the patch brackets ExoPlayer's per-tick `discardBuffer(position - backBuffer, toKeyframe)`
in `doSomeWork`, and makes `SampleQueue.discardTo` ask the extension how far to discard while it
holds the queue's lock. The extension reads the queue's own table (times, byte offsets, sizes,
keyframe flags) and returns the time of the oldest keyframe from which the samples behind the
position are no more bytes, and no more seconds, than those after it. When no keyframe is recent
enough, the queue keeps nothing behind, without the keyframe alignment. The rule holds per queue
(video, audio, a disabled track), so it holds for their sum. Nothing is counted on the loading
thread; per tick it is a few binary searches and at most one GOP of samples per queue.

- **Floor**: a queue with at most 2 MiB behind the position is never trimmed. Subtitle queues
  hold a few KiB for a whole film and often nothing ahead during a pause in the dialogue; without
  the floor a rewind would find their cues gone.
- **Only that one discard**: the rule applies only to a discard to exactly the time the bracket
  announced, on the same thread. Discards after a seek and in the escape below are left as media3
  does them, and if an exception ever skipped the end of the bracket, no other discard is affected
  and the next tick replaces it. A period whose time is shifted (media3 wraps one only for a non-zero
  offset) keeps the time-only back buffer.

As a last resort, the patch also raises that 500 ms in ExoPlayer's continue-loading check to 8 s,
so the back buffer is dropped before the decoders run dry. Below 8 s buffered, loading therefore
starts again where it would without a back buffer. With 8 s or more buffered nothing changes.

The cost: the back buffer takes part of the byte target from the media ahead, so on a link slower
than the film's busiest scenes less is gathered in the quiet ones to carry playback through them.
In the simulation, with a link of 11 MB/s and a 4K film of 60 to 95 Mbit/s, the least forward buffer
was 1.9 s against Plex's 8.3 s (no stall in either). With a 128 Mbit/s minute on an 8 MB/s link both
stall, 11 times against Plex's 10. An escape of 4 s made this worse (more stalls than Plex at 11 to
14 MB/s); 10 s and more emptied the back buffer at a steady 60 Mbit/s. Set `backBufferSeconds` to 0
on a link slower than the films it plays.

The rule is checked on the JVM by `BackBufferSimulationTest`: a tick-by-tick model of loading,
playback and discarding with the load control's and ExoPlayer's rules, over the bitrate profiles of
the stalls, a 128 Mbit/s scene, a 10 s GOP, a busy scene followed by a quiet one, a halved target
and a 4K film, on a link of 25 MB/s and on links of 8 to 14 MB/s. Each run is compared with Plex's
own behaviour on the same profile and link: no stall where Plex has none, at most a tenth more
where Plex stalls too, and a least forward buffer of at least 0.4 of Plex's (0.2 on the slow links).
The release that stalled freezes in five of the profiles at 25 MB/s.

### What only the new player gets

The cache table exists only in `libPlexVideoNext.so`. The legacy library has fixed sizes built
into its code (50 MiB ring, 15 MiB prefill) and is not changed, so with the legacy player only
the load control and transfer size changes apply. Which player runs is decided by a feature
gate in the JavaScript bundle (`usePlayerNextGates`).

The native table is patched only when the APK carries the library, so patch the full split
set (APKM / XAPK / APKS), not the base APK alone. The patch logs a warning otherwise.

### Not changed

Live TV thresholds, the non-PMS engine (`NonPmsBufferPolicy`), the 2 second prefill timeout,
and the seek scheduling in the JavaScript bundle.

## Patch: Disable telemetry

Enabled by default. Each channel is a patch option, so it is chosen when the app is patched
(Morphe Manager shows the options before patching), not at run time.

| Option | Default | Blocks |
|--------|---------|--------|
| `blockPlexAnalytics` | on | `analytics.plex.tv`: usage events and impressions |
| `blockSentry` | on | `sentry.io`: crash reports, traces, replays |
| `blockStatsigEvents` | on | `features.plex.tv/v1/rgstr` (Plex's Statsig proxy, where the requests really go), `prodregistryv2.org`, `statsigapi.net`, `beyondwickedmapping.org`: exposure logging; `cloudflare-dns.com`: the lookup of fallback hosts |
| `blockStatsigConfig` | on | `features.plex.tv/v1/initialize`, `featureassets.org`, `assetsconfigcdn.org`, `statsig.com`, `statsigcdn.com`: the flag request, which carries the account id, a device id and device details |
| `blockKochava` | on | `kochava.com`, `smart.link` and the tracker's alternative hosts |
| `blockVizbee` | on | `metrics.claspws.tv`, `events.claspws.tv`, `mixpanel.com` |
| `blockGiphy` | on | `pingback.giphy.com` |
| `blockAdMeasurement` | on | `adsmeasurement.com` |
| `blockAds` | on | Google ad servers; ad supported content may stop playing |
| `blockFirebase` | on | `firebaseinstallations.googleapis.com` and the other Firebase hosts, plus the push token registration through Google Play services; push notifications stop working |
| `removeAdvertisingId` | on | removes the `AD_ID` permission from the manifest |

Requests are stopped at the app's network entry points, by host:

- React Native `NetworkingModule.sendRequest` and nitrofetch (`NitroRequest`,
  `HybridNitroCronet.newUrlRequestBuilder`): everything JavaScript sends. A blocked URL is
  replaced with `http://127.0.0.1:1/`, which fails without opening a connection.
- Every `URL.openConnection()` call in the app (31 call sites): throws `IOException`.
- Every `InetAddress.getByName` / `getAllByName` call in the app (25 call sites), which is how
  OkHttp resolves hosts: throws `UnknownHostException`.

The SDKs still run and collect; their uploads fail. Blocked hosts are logged once each:
`adb logcat -s System.out | grep PlexSeek`.

Firebase is special: its installation request carries the SHA-1 of the APK signing certificate
(`X-Android-Cert`), and the push token registration goes to Google Play services over IPC, not
HTTP. `blockFirebase` blocks the hosts and makes `GmsRpc.startRpc` fail the way it does when
Google Play services are missing.

Not covered: traffic to your own Plex Media Server and to plex.tv, and anything that resolves
hosts in native code outside nitrofetch.

## Patch: Faster exact seeking

Seeking in Plex is frame exact: the demuxer jumps to the keyframe before the position, and the
decoder runs through every frame up to it without showing them. Measured on a Google TV
Streamer, that run is what a seek waits for (0.3-0.6 s inside the buffer).

| Option | Default | What it does |
|--------|---------|--------------|
| `decoderOperatingRate` | 240 | Operating rate given to the video decoder. media3 passes the stream's frame rate (the decoder logged `operating rate 23.976`), which gives a hardware decoder no reason to hurry. 0 keeps that. |
| `skipNonReferenceFrames` | on | Marks H.264 frames with `nal_ref_idc == 0` in every slice as not depended on, so media3 1.11 leaves them out of the decoder before the seek position (`shouldDiscardDecoderInputBuffer`). Plex's FFmpeg extractor never sets that flag itself. Other codecs are untouched. |

Both are logged once: `PlexSeek: decoder operating rate ...`, `PlexSeek: skipped N non-reference frames ...`.

## Patch: Keep playing after confirming a seek

A bug of the new player in Plex 2026.23.1, not of these patches: it also happens with every
player patch turned off. After a seek is chosen on the seek bar (long press left or right, then
select), the film stays paused at the new position.

A press of the select key reaches two listeners: the player's own JavaScript, and, because
the player never claims this key, React Native's focus system, which treats the key coming up
as a click on the focused control. "Down" confirms the seek. If the key comes up after the seek
has started, about 100 ms later, the click lands on play/pause. A real remote press is always
that long; a key injected with `adb shell input keyevent` is not, so it does not show the bug.

The patch notes a seek command from JavaScript that arrives while the select key is down
(`PlatformPlayerAdapter.seek`, `PlayerNextModule.seek`), and keeps that press's "up" from
React Native (`KeyHandlerController.onInterceptedKeyDispatched`). It also tells the player's
JavaScript "up" together with "down" for the confirming keys (`KeyHandler.emitOnKeyEvent`).

Measured on a Google TV Streamer with the confirm key held for 150 ms: 3 of 4 seeks stayed
paused without the patch, 0 of 6 with it. Logged as `PlexSeek: select came up after it
confirmed a seek ...`.

## Patch: Use the new player by default

Plex picks the player in JavaScript (`resolvePlayerNext`):

1. Amazon Vega OS: always the new player.
2. Statsig gate `player_next_kill`: always the previous player.
3. Since 2026.24.1, Web TV (`Platform.isWebtv`): always the new player.
4. Setting **Next Player** = On: new. = Off: previous.
5. Automatic (the default): new only for development builds, Plex employees and testers
   (2026.24.1 adds the `external_tester` role), or accounts with the Statsig gate `player_next`.

The patch changes step 5 to "new". It replaces six bytes of Hermes bytecode in
`assets/index.android.bundle` at every copy of that step (the development-build and employee
checks become `true`) and recomputes the SHA-1 at the end of the file. Choosing Off still gives
the previous player, and the kill gate still wins.

Plex 2026.23.1 (Hermes bytecode version 96) has one copy, the function itself. Plex 2026.24.1
(bytecode version 99, which renumbers the opcodes) also inlines the function into `isPlayerNext`
and the hook `useIsPlayerNext`, so it has three copies, and all three are patched.

This matters for the other two patches: the larger read-ahead cache only exists in the new
player, and with Statsig blocked the gate would never turn it on.

Each copy is found by its instruction bytes, from the kill-gate check to the return, with string
ids and registers left open. The patch reads the bytecode version and expects an exact number of
copies for it; it fails with a message on another bytecode version, a changed function, or a
bundle that is already patched.

## Patch: Audio codec priority

When the server has to convert the audio of a film (DTS, TrueHD, FLAC 7.1, ...), it chooses the
codec itself from the list the app sends; the order of that list does not count. Plex 2026.24.1
sends lists such as `aac,pcm,mp3,ac3,eac3`. Its channel limits for AAC and the other codecs are
written for the `http` protocol while the stream is `hls`, so the server never applies them, and
a DTS 5.1 film arrives as AAC 5.1 at 774 kbit/s. This patch lets you choose the order, for
example AC3 (Dolby Digital) first, which a receiver on an optical (S/PDIF) link can play.

The patch is enabled by default, but **the list is off until it is switched on in the editor**
(or with the option `activeByDefault`): until then every request leaves the app unchanged. The
settings row and the launcher entry below are added even while the list is off.

### The editor

- In Plex: Settings, Video & Audio, the row **Audio codecs** (Аудиокодеки on a device set to
  Russian) right below Passthrough. Only for bundles whose module numbers the patch knows (Plex
  2026.24.1). If the row breaks Plex settings after the first 30 seconds, the startup guard does
  not notice; switch it off in the editor from the home screen entry.
- From the home screen: **Plex audio codecs**. It shows Plex's banner, so only the name tells
  them apart.
- Over adb: `adb shell am start -a android.intent.action.VIEW -d plexseek-audio://codecs`.

It has a switch for the whole list, one row per codec (switch it on or off, move it up or down),
a status line with what Plex offered and what was sent last time, and buttons for "Allow codecs
Plex does not offer", "Show entry in Plex settings" and "Reset to defaults". Changes are saved at
once and apply from the next playback. The list cannot be left without a codec the server can
encode to (AC3, EAC3, AAC, MP3, Opus, Vorbis, FLAC).

### What changes in the request

Only URLs with an `X-Plex-Client-Profile-Extra` parameter: the decision request and the playback
request (`start.m3u8`, `start.mkv`, `start.mpd`), which carry the same profile.

| | Plex | With the list on |
|---|---|---|
| Audio codecs of the transcode target | Plex's list for the device | The codecs switched on, in your order, that Plex offered. A codec Plex did not offer is never added, unless "Allow codecs Plex does not offer" is on. |
| Codec the server converts to | the server's choice | The first codec of the list the server can encode to. Every other encodable codec gets an `add-limitation` with `audio.channels` 0 and `onlyTranscodes=true`: the server may still copy it, but never converts to it. |
| Codecs switched off | | Also removed from Plex's `add-transcode-target-codec` directives. |

Everything else stays as Plex sends it: its own limitations, the music and photo profiles, and
the other parameters, `directPlay`, `directStream` and `directStreamAudio` included. Applying the
list twice gives the same URL, and a URL the patch cannot parse is sent unchanged.

Checked with decision requests against Plex Media Server 1.43.3, with the requests Plex
2026.24.1 sent on 2026-12-20, and the default list (AC3 first):

| Source audio | Plex | With the list on |
|---|---|---|
| DTS 5.1 | AAC, 6 channels, 774 kbit/s | AC3, 6 channels, 640 kbit/s |
| TrueHD 5.1 | AAC, 6 channels, 774 kbit/s | AC3, 6 channels, 640 kbit/s |
| FLAC 7.1 | EAC3, 8 channels, 1032 kbit/s | AC3, 6 channels, 640 kbit/s |
| PCM 5.1, Plex allows audio copy | copied | copied |
| DTS 5.1, Plex allows audio copy and offers DTS | copied | copied |

Other lists, DTS 5.1: EAC3 first gives EAC3, 6 channels, 774 kbit/s; AAC first gives what Plex
gets; AC3 alone gives AC3 even where Plex would copy DTS, as DTS is then off. With DTS first and
"Allow codecs Plex does not offer", the server copies DTS when Plex allows audio copy and converts
to AC3 otherwise.

What to know when choosing the order:

- AC3 carries at most 6 channels: 7.1 is mixed down to 5.1.
- EAC3 turns stereo into 5.1, at 774 kbit/s. It does not pass through an optical link.
- MP3 is stereo only. AAC, Opus, Vorbis and FLAC reach a stereo PCM output as stereo.
- PCM, DTS (`dca`) and TrueHD cannot be encoded to. Switching them only matters when Plex asks
  for audio copy (`directStreamAudio=1`).
- Direct play is never affected.

### Options

| Option | Default | What it does |
|--------|---------|--------------|
| `activeByDefault` | off | Use the list from the first start, without opening the editor. |
| `defaultOrder` | `ac3,eac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis` | The list the editor starts with, most preferred first. A leading `-` turns a codec off; codecs left out are appended, switched on. |
| `settingsRow` | on | The **Audio codecs** row in Plex's audio settings. |
| `launcherEntry` | on | The **Plex audio codecs** entry on the home screen. |

### Where it hooks

- The decision request: `NetworkingModule.sendRequest`, the `NitroRequest` constructor and
  `HybridNitroCronet.newUrlRequestBuilder`, the entry points "Disable telemetry" uses. Each patch
  adds its own call, so this one works with telemetry blocking on or off.
- The playback request: media3's `OkHttpDataSource.open` (server items) and
  `DefaultHttpDataSource.open` (provider items), right where they turn the request URI into a
  string.
- `MainApplication.onCreate`: gives the extension the app context for its settings.
- The settings row is a small JavaScript file, `assets/plexseek-audio-codecs.js`, which the
  extension runs right after Plex's bundle (in the `JSBundleLoader` asset loader). It needs the
  Metro module numbers of the bundle, which change with every Plex build, so the patch keeps them
  by the source hash in the Hermes header. For another bundle (2026.23.1 included) it leaves the
  row out with a warning; the list itself still works. If Plex stops within 30 seconds of loading
  the script on two starts in a row, the script is no longer loaded; "Show entry in Plex
  settings" in the editor turns it back on.

## Patch: Player log to logcat

A diagnostic patch, **off by default**: it is applied only when it is selected, in Morphe
Manager or with `-e "Player log to logcat"` on the command line. It has no options.

Plex's Kotlin code, the players included, logs through `LogKt.logDebug`, `logInfo`, `logWarn` and
`logError`, and each of them ends in the native `NativeLog.write(level, message)`. None of it
reaches logcat, so lines such as `[LoadControl] New bitrate: ...`, `[LoadControl] Target buffer
size reached ...` or `[DemuxCache] Memory pressure ...` never show up there. The patch calls the
extension with the same level and message right before each `NativeLog.write` call (four in Plex
2026.24.1, one per level, and nothing else calls it), and the extension writes the line to logcat:

```bash
adb logcat -s PlexLog
```

- Levels map to logcat priorities: debug D, info I, warning W, error E (with the stack trace Plex
  appends, one logcat line per line).
- The value of every key ending in `token`, and of `Authorization`, case ignored, is replaced
  with `***` before the line leaves the app: `X-Plex-Token=...` in URLs (also URL-encoded once or
  more, `%3D`, `%253D`), `X-Plex-Token: ...` headers, `Authorization: Bearer ...` (the scheme
  stays), `"authToken":"..."` in JSON, `(X-Plex-Token, ...)` Kotlin pairs. Other parts of URLs,
  such as server addresses, are kept. The masking is by pattern, not a guarantee: check a capture
  before sharing it.
- A line repeated back to back (the load control logs one on every call) is written once, then
  as `(repeated N more times) ...` at most every 10 s and when another line comes.
- Lines longer than 1000 characters are split, as logcat cuts long entries.
- The hook never throws, and Plex's own logging is unchanged.

It logs a lot: leave it off for normal use. Plex's JavaScript and native code log through other
paths, which this patch does not cover.

## Build

Needs JDK 21. The Android SDK is not needed: the extension is compiled against the Android API
stubs of `com.google.android:android:4.1.1.4` from Maven Central, which are only on the compile
classpath and never put into the app, and turned into dex with D8 by the `dexExtension` task.

```bash
./gradlew buildAndroid
# -> patches/build/libs/patches-<version>.mpp
```

Without a JDK, in a container:

```bash
docker run --rm -v "$PWD":/work -w /work eclipse-temurin:21-jdk ./gradlew --no-daemon buildAndroid
```

`buildAndroid` and `check` also run `testExtension`: the tests of the audio codec rewrite on the
JVM (`extension/test`), and `node --check` of the settings script when node is installed. The
rewrite is a port of the reference model `extension/test/ref/audio_codec_ref.py`; to compare the
two byte for byte over all codec orders:

```bash
python3 extension/test/ref/compare.py cases extension/test/resources /tmp/cases.tsv
./gradlew testExtension -PrefCases=/tmp/cases.tsv
```

## Use

Morphe Manager: open the "Add to Morphe" link above on the device, or add
`github.com/hartmanfrost/plex-seek-patches` as a patch source, then patch the Plex split set
(APKM / XAPK / APKS). A `.mpp` file from the releases can also be loaded as a local source.

Command line, with [morphe-desktop](https://github.com/MorpheApp/morphe-desktop):

```bash
java -jar morphe-desktop-all.jar patch -p patches-<version>.mpp \
  -e "Faster seek buffering" -OstartBufferMs=500 -OdemuxCacheMb=192 \
  -o plex-patched.apk plex.apkm
```

A patched APK is signed with a different key, so the stock Plex has to be uninstalled first
(sign-in and settings are lost) and Google Play will no longer update it. Later updates install
over it as long as they are signed with the same key: keep the keystore.

## How the targets are found

No obfuscated names are used.

- Load controls: by the log line `[LoadControl] Target buffer size reached with less than
  500ms of buffered media.`; the other methods and the fields by shape in that class.
- ExoPlayer's continue-loading check (only with a back buffer): the one method that calls the
  load controls' `shouldContinueLoading` through their interface twice, with the long 500000 once
  in between. The stuck-player detector's own 500 ms elsewhere is left as it is.
- ExoPlayer's per-tick discard (only with a back buffer): the field its constructor stores
  `getBackBufferDurationUs` in, read in the method that opens the trace section `doSomeWork`,
  subtracted and passed to a `(long, boolean)` call; exactly one such site.
- `SampleQueue.discardTo` (only with a back buffer): the one `(long, boolean, boolean)` method that
  takes a lock and calls a `(long, int, int, boolean) -> int` and an `(int) -> long` method of its
  own class (`findSampleBefore`, `discardSamples`). The sample table fields come from those two;
  the hook goes inside the range whose catch-all handler releases the lock.
- Cache tier: the `int` field store before the log line `[DemuxCache] Tier `.
- Transfer size: the literal 8192 in the JNI binding classes (their names are kept for native
  registration) and in the method that calls `requiredSize()`.
- Native table: by its content (twelve `size_t` values), so no offset is tied to a build or ABI.
- Audio codec request URLs: the two media3 data sources by their messages (`Malformed URL`,
  `Unexpected error while disconnecting`) and their single `Uri.toString()` call; React Native,
  nitrofetch and the application class by their kept names.
- Plex's Java log: every call of `NativeLog.write(int, String)`, a kept name; the patch fails
  unless `LogKt.logDebug`, `logInfo`, `logWarn` and `logError` each make one.

The patch fails with a clear message instead of guessing when a shape no longer matches.

## Layout

- `patches/` - the patches (Kotlin), and the settings script of the audio codec patch.
- `extension/` - Java code added to the app: the memory budget and the back buffer rule, the
  telemetry blocker, the audio codec rewrite and its editor, and the log mirror.

## License

GPLv3, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Built from the
[Morphe patches template](https://github.com/MorpheApp/morphe-patches-template).
