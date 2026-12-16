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
- Subtitles are white with a thin dark outline and no box, and can be shifted earlier/later by any amount
  (timer button in the TV player controls; resets when playback stops).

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
