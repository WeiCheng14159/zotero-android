# Zotero Podcast

[![CI](https://github.com/WeiCheng14159/zotero-android/actions/workflows/ci.yml/badge.svg?branch=master)](https://github.com/WeiCheng14159/zotero-android/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/WeiCheng14159/zotero-android?include_prereleases&sort=semver)](https://github.com/WeiCheng14159/zotero-android/releases)
[![License: AGPL v3](https://img.shields.io/badge/license-AGPL--3.0-blue.svg)](COPYING)

Listen to your papers. Zotero Podcast is a fork of [Zotero for Android](https://github.com/zotero/zotero-android)
that reads PDFs aloud with a podcast-style player, including in the background with the screen off.

> Unofficial fork, not affiliated with or endorsed by the Corporation for Digital Scholarship.
> “Zotero” is a registered trademark of the Corporation for Digital Scholarship.

## Features

- **One tap to listen.** The headphones button in the reader's top bar starts reading from the page you are on.
- **Podcast-style player** docked under the top bar: play / pause, previous / next sentence, a seek bar with
  elapsed and remaining time, and playback speed from 0.75× to 2× (remembered).
  It shrinks to a slim mini player in full-screen mode.
- **Sections on the progress bar.** The paper is split into its sections (title & authors, abstract,
  introduction, method, evaluation, conclusion, references, …) shown as chapters on the seek bar.
  Tap near a chapter boundary or pick one from the Sections menu to jump straight there; parts most
  listeners skip (front matter, acknowledgments, references, appendix) are drawn fainter.
- **Follows along.** The sentence being read is highlighted and kept in view; tap a paragraph's
  “read from here” button to jump.
- **Background playback.** Keeps reading with the screen off or in another app, with controls in the
  notification, on the lock screen and in the quick-settings media player.
- **Plays nicely with other audio.** Pauses for calls, navigation prompts and unplugged headphones,
  and resumes after short interruptions.
- **Clean text.** Sentence splitting, citation markers dropped and hyphenated line breaks joined, using
  Zotero's own structured document text. Uses the phone's text-to-speech voices (Settings › Text-to-speech output).

Everything else (library, sync, annotations, EPUB / snapshot reading) is upstream Zotero for Android.
Read aloud is currently available for PDFs.

## Install

1. Download `Zotero-Podcast-<version>.apk` from the [latest release](https://github.com/WeiCheng14159/zotero-android/releases),
   or the APK artifact of any [CI run](https://github.com/WeiCheng14159/zotero-android/actions/workflows/ci.yml).
2. Open it on the phone and allow installing from that source when asked.

The app (`org.zotero.android.debug`) installs next to the official Zotero app with its own data, so sign in
and let it sync. Builds are signed with the repository's debug key, so new versions install over old ones.

## Build from source

Requirements: JDK 17, Android SDK (platform 37, build-tools 37), Python 3.

```bash
git clone --recurse-submodules https://github.com/WeiCheng14159/zotero-android.git
cd zotero-android
echo "sdk.dir=$HOME/Android/Sdk" > local.properties

# Bundle the web assets the app ships with (same order as CI)
for s in bundle_translators.py bundle_translation.py bundle_pdf-worker.py bundle_citation_proc.py \
         bundle_csl_locales.py bundle_styles.py; do python3 scripts/$s; done
for s in bundle_utilities.sh bundle_reader.sh bundle_document-worker.sh; do bash scripts/$s; done

./gradlew testDevDebugUnitTest assembleDevDebug
adb install -r "app/build/outputs/apk/dev/debug/Zotero Podcast.apk"
```

## CI/CD

| Workflow | Trigger | What it does |
| --- | --- | --- |
| [`ci.yml`](.github/workflows/ci.yml) | Pull requests, pushes to `master` | Unit tests, debug APK uploaded as an artifact |
| [`release.yml`](.github/workflows/release.yml) | Tags `v*` | Tests, builds and publishes a GitHub release with the APK and `SHA256SUMS.txt` |
| [`android.yml`](.github/workflows/android.yml) | Tags | Upstream Google Play publishing; only runs in `zotero/zotero-android` |

Shared setup (JDK, Gradle cache, Python, asset bundling) lives in
[`.github/actions/prepare-build`](.github/actions/prepare-build/action.yml). Dependabot keeps the actions up to date.

To cut a release:

```bash
git tag -a v1.0.0 -m "Zotero Podcast 1.0.0"
git push origin v1.0.0          # v1.1.0-beta.1 style tags become pre-releases
```

The tag sets the app's version: `v1.2.3` builds versionName `1.2.3` and versionCode `10203`, so each release
installs over the previous one. Local builds can do the same with `./gradlew assembleDevDebug -PreleaseVersion=1.2.3`.

## Project layout

The read-aloud feature lives in
[`app/src/main/java/org/zotero/android/screens/reader/readaloud`](app/src/main/java/org/zotero/android/screens/reader/readaloud):

| File | Role |
| --- | --- |
| `ReadAloudController` | Player state machine: queueing, seeking, speed, interruptions, engine recovery |
| `ReadAloudSpeaker` | Android `TextToSpeech`, audio focus, “becoming noisy” handling |
| `ReadAloudWebBridge` | Sentence segments and highlighting from the bundled Zotero reader |
| `ReadAloudPlayerBar` | Compose player UI |
| `ReadAloudPlaybackService` | Foreground media service: notification, lock screen, wake lock |
| `ReadAloudChapters` | Splits the paper into sections from the document outline, headings and inline abstract |
| `ReadAloudMedia`, `ReadAloudText` | Pure helpers, covered by unit tests |

## Known limitations

- Headset / Bluetooth play-pause buttons may go to the app that last played music, because the speech
  audio is played by the text-to-speech engine rather than the app itself.
- Read aloud stops when you leave the paper.

## License

AGPL-3.0, same as upstream. See [COPYING](COPYING).
