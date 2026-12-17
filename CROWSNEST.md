# Crow’s Nest

An Android TV / Google TV build of the [Jellyfin Android app](https://github.com/jellyfin/jellyfin-android).
It shows your server's own web interface, so server-side custom CSS and injected scripts look and behave the same as
in a browser. Video plays in the native ExoPlayer.

Changes from upstream:

- Appears on the Android TV launcher (banner, leanback launcher entry, no touchscreen required).
- Opens jellyfin-web in its TV layout (D-pad navigation). Change it in Settings → Display → Display mode.
- Remote-friendly focus on the server screen and in the web view; phone-only prompts are hidden on TV.
- Updates itself from this repo's GitHub releases.
- Reports itself to the server as "Crow's Nest TV", and on TV devices tags the page with `<html class="cnest-tv">`
  (and `window.CrowsNestTV`), so server-side CSS/scripts can give the TV its own layout without touching browsers.
- The video player works with the remote: OK pauses and shows the controls, Left/Right skip 10 s, Up jumps to
  subtitles/audio, Back hides the controls. On TVs the controls use a TV layout (`res/layout-television`).
- Text subtitles use Inter (OFL, see `third_party/Inter-LICENSE.txt`) in light silver with a thin round outline and a
  soft shadow. They follow the picture: in the black bars when there's room, otherwise right at the picture's edge.
  They can be shifted earlier/later by any amount (timer button in the TV player controls; resets when playback stops).
  Picture-based subtitles (PGS) keep media3's own rendering.
- Caches server images, posters, logos, and icons locally (320 MB disk cache plus a small RAM cache, keyed by
  Jellyfin's `tag` hash so updated artwork refreshes automatically). Scripts are left to the WebView's own cache so
  V8 can reuse compiled code between launches (intercepted responses never get a code cache), and the app
  keeps the WebView renderer at high priority on TV. Held D-pad repeats are paced so scrolling stops when you let go.
- `NativeInterface.restartApp()` relaunches the app (the server-side TV menu's Restart button uses it).
- Games plugin support (pages under `/Games/Web/`, e.g. the Jellyfin Games plugin's
  player): when the page calls `CrowsNestGames.setCapture(true)`, every remote key, including Back, goes to the page
  (`window.cnestGamesKey(code, down, repeat)`) instead of the app, so Back opens the game's own menu and never leaves
  the game. Gamepad buttons and sticks still reach the WebView's Gamepad API and are also reported to
  `window.cnestGamesPad(deviceId, kind, name, value, deviceName)` (fallback; connect/disconnect as `device` events).
  Physical keyboards keep typing into the page. Without capture, Back on such a page goes back in its own history.
  Code: `webapp/GamesBridge.kt`, hooked from `MainActivity.dispatchKeyEvent` / `dispatchGenericMotionEvent`.

## Building

JDK 17+, Android SDK. `./gradlew assembleLibreDebug` for a test build.
For a release build you can inspect with `chrome://inspect` over adb, add `-Pcrowsnest.webdebug=true`
(never for published releases).

## Releasing an update

```
scripts/release.sh 1.0.1 "What changed"
```

This builds a signed release APK, tags it and publishes a GitHub release. Installed copies offer the update the next
time they start. Releases must always be signed with the same key, or installed copies can't update.

Licensed under GPL-2.0, like upstream.
