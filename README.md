# Snagly Browser

A small Android browser with **built-in video downloading** — a mobile port of the Snagly desktop extension's
logic, limited to two features and with **no limits, no accounts, no licence checks, no analytics**:

1. **Single download** – grab the video on the current page (or from a video card) at the resolution you pick.
2. **Bulk download** – tick many video cards / episodes, tap *Download*, and each one is resolved and saved automatically.

## How it maps to the extension

| Desktop extension | This app |
|---|---|
| `webRequest` sniffing of `.m3u8` / `.mpd` / `.mp4` / `.webm` (+ content-type, 300 KB minimum, ad & preview filters) | `WebViewClient.shouldInterceptRequest` → `Sniffer` / `Detect` (same filters; files are verified with a 1-byte range probe) |
| Resolution list from HLS `STREAM-INF` / DASH `Representation` | `Hls.kt`, `Dash.kt`, `QualityBuilder` |
| Download button on video cards in search results, no need to open the extension | `assets/overlay.js` injected into every page – a ⬇ button on each detected card (port of the extension's card heuristics) |
| Resolution shown on the card's button | Tap ⬇ → the card's page is opened in a hidden WebView, the stream is sniffed and the best resolution appears on the button (menu → *Auto-detect resolution on cards* does this for visible cards automatically) |
| Bulk bar: checkboxes, "+ This page", "All", fallback order | *Bulk select mode* in the ⋮ menu: ✓ on every card, **+ Page**, **All**, **Clear**, **Download (N)**; quality target + *higher-first / lower-first* fallback in the menu |
| Segment downloader, 8 connections, AES-128, retries | `Downloader.kt` (8 parallel segments, AES-128, 6 retries, parallel ranged downloads for plain files) |
| ffmpeg/mp4-muxer in the browser | `Remux.kt` (Android `MediaExtractor` + `MediaMuxer`, no re-encode) |

Files are saved to **Movies/Snagly**.

## Using it

* Browse normally. On video lists you get a **⬇** on every card; tap it to see the resolutions and choose one.
* On a video page a **floating download button** appears as soon as a stream is detected, and a **⬇ Download** pill sits on the player.
* **Bulk**: ⋮ → *Bulk select mode*, tick cards (or **All**), tap **Download (N)**. Scroll/paginate and keep selecting – the selection is kept.
* Downloads run in a foreground service with a notification; ⋮ → *Downloads* shows progress, cancel, retry, open.

## Build

**Easiest – GitHub Actions:** push to `main`; the workflow in `.github/workflows/build.yml` builds the APK. Download it from
the run's *Artifacts*, or push a tag (`git tag v1.0.0 && git push --tags`) to get it attached to a Release.

**Locally:** open the folder in Android Studio (Koala or newer, JDK 17) and run, or `./gradlew assembleDebug`
→ `app/build/outputs/apk/debug/app-debug.apk`.

## Known limits

* **DRM** (Widevine / FairPlay / SAMPLE-AES) streams are detected and skipped, same as the extension.
* **Live streams** are not supported. DASH support covers `SegmentTemplate` (number / time / timeline) and single-file `BaseURL`; `SegmentList` is not implemented.
* Bulk resolves each page in a hidden WebView (up to 20 s per page). Sites that need a real tap on a play button or show a captcha may fail – use the single download for those.
* The injected overlay talks to the app through a JavaScript bridge that any page can call; the worst a page can do is start a video download. Don't sideload this as a general-purpose hardened browser.
* The sandbox where this was written had no Android SDK, so the first Gradle build happens on your side / in CI. The HLS/DASH parsers, detection rules, quality fallback and the overlay's card detection were unit-tested separately.

Only download content you have the right to save.
