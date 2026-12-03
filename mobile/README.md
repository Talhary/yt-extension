# Video Downloader (Android)

A very small native Android app (plain Java, about 50 KB). Paste a video link, tap **Open**: the app opens the page in
its own browser view, finds the video streams the page loads, and downloads the one you pick to
`Downloads/YT-Downloader`. You can also **share** a link to the app from a browser or chat.

## Build
```
powershell -ExecutionPolicy Bypass -File build.ps1            # builds bin\VideoDownloader.apk
powershell -ExecutionPolicy Bypass -File build.ps1 -Test      # also runs the host-side tests of the core
powershell -ExecutionPolicy Bypass -File build.ps1 -Install   # and installs it with adb
```
No Gradle: `aapt2 -> javac -> d8 -> zipalign -> apksigner` (SDK in `C:\android`, else Android Studio's SDK).
`release.keystore` is created on the first build; keep it, updates must be signed with the same key.
Android 10+ (API 29).

## How it works
| file | what |
|---|---|
| `MainActivity` | paste box, Open, list of downloads (tap to open / cancel) |
| `BrowserActivity` | WebView; sees every request at the network level (`shouldInterceptRequest`) and runs `assets/sniffer.js` in the page |
| `Stream`, `Bodies` | streams found (ranked: really loaded first, links found only in page text last) and playlist copies the page received |
| `Pipeline` | quality choices for a stream; runs HLS / DASH / file downloads |
| `Hls`, `Dash` | playlist / manifest parsing (pure Java) |
| `Segments`, `Http` | parallel in-order segment download, AES-128, junk-byte trimming, retries with backoff, Referer / Origin / cookies |
| `Mux`, `Saver` | MediaExtractor + MediaMuxer (no re-encoding) and saving into Downloads |
| `DownloadService` | foreground service with a progress notification |

The pure-Java core (`Util`, `Http`, `Hls`, `Segments`, `Dash`) is tested on the PC with a local HTTP server
(`test/CoreTest.java`): PNG-wrapped segments, AES-128, 429 retries, DASH templating, signed manifest queries.

## Opening a link in this app from another app
| how | what the other app / user does |
|---|---|
| **Share** | "Share" a link or message in any app, pick *Video Downloader* (text/plain) |
| **Open with** | open a web link and choose *Video Downloader* (http/https). Android 12+ only offers this if you pick it in the chooser or set it as default; with Chrome as default browser, use Share instead |
| **Selected text** | select a link in any app, then *Video Downloader* in the selection menu (PROCESS_TEXT) |
| **Own link scheme** | `ytdl://open?url=https%3A%2F%2Fsite%2Fvideo` or `ytdl://https://site/video` (also `videodl:`), usable from other apps and web pages |
| **Explicit intent** | action `com.ytdl.mobile.action.OPEN` with data = the link, or extra `url` / `android.intent.extra.TEXT` |

Java from another app:
```java
Intent i = new Intent("com.ytdl.mobile.action.OPEN", Uri.parse("https://site/video"));
i.setPackage("com.ytdl.mobile");
startActivity(i);
```
From a PC: `adb shell am start -a android.intent.action.VIEW -d "ytdl://open?url=https%3A%2F%2Fsite%2Fvideo"`.
Only http(s) links are accepted (`Links.java`): `file:`, `javascript:`, `content:` and other schemes are refused,
including when wrapped inside a `ytdl://` link. A handed-over link opens the browser view straight away.

## Ad blocker
Android's WebView can't run Chrome extensions, so uBlock Origin Lite itself can't be loaded. The app does the same
job natively with the public lists uBOL is built from (uBlock filters, badware, privacy, unbreak, EasyList,
EasyPrivacy, Peter Lowe's hosts): `Adblock` (rules), `FilterLists` (download + ETag updates), `BlockEngine`
(state; checks for new rules at **every launch** and every **24 hours** via JobScheduler, `UpdateJob`).
Blocked requests are answered with nothing and are never listed as videos. Element-hiding rules hide the empty boxes.
Switch it off or force an update from the home screen. Rules with options it can't honour (`$redirect`, `$csp`,
`$removeparam`, scriptlets, regex rules, `:has()` selectors) are skipped, so it blocks less than the real
uBOL but won't break pages with a rule it doesn't understand.

## Not supported
Live streams, DRM (Widevine/PlayReady/FairPlay), `SAMPLE-AES`, byte-range HLS, and players that stream through
MediaSource without any link the page ever loads (the app says so, and "Copy details" gives a report).
