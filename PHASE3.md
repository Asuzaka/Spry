# Phase 3 — polish and release prep

## Cold start and the startup profile

Measured on the x86_64 emulator with the release build, opening straight from a `VIEW` intent.
Each figure is the median of 6–8 cold starts and counts from process start to the first page
drawn.

| File | No ahead-of-time compile | Profile compile | Everything compiled |
|---|---|---|---|
| 262-page PDF | 301 ms | 311 ms | 314 ms |
| `features.pptx` | 266 ms | — | 273 ms |
| `features.docx` (first text) | 202 ms | — | 180 ms |

Compiling the app's code ahead of time makes no measurable difference. The time goes to
reading the file and to MuPDF's native code, not to running Kotlin. So the app ships a
hand-written profile (`app/src/main/baseline-prof.txt`) rather than a generated one:

- It lists all of the app's classes and the MuPDF binding.
- AGP expands it to about 2,100 methods.
- Google Play uses it at install time.

ProfileInstaller (the AndroidX library that applies a profile outside Play) was left out. It
would add dependencies and a startup step for a gain these numbers don't show.

These are emulator figures on a fast desktop CPU. The spec's low-end phone test still needs a
real device.

## Accessibility

- **TalkBack text.** TalkBack can now read what the custom-drawn views show. A small helper
  (`A11y.kt`) gives TalkBack one text item per piece of content on screen, with its position, so
  touch exploration and swiping both work.
  - PDF and EPUB: a "Page 3 of 120" item, then each text block of the page. MuPDF extracts the
    text on the engine thread the first time a page is shown while a screen reader is on.
  - PowerPoint: a "Page" item, then each text box.
  - Word: each paragraph (with its bullet or number), each table read row by row, and
    "Picture" for pictures.
  - Excel: each non-empty cell on screen, read as "B3, 12/13/2025", frozen panes included.
  - Scroll forward and back actions move about one screen.
- **Bar and tabs**
  - The page bar and sheet tabs are now 48 dp tall, the minimum touch target.
  - The page total reads as "of 120".
  - The selected sheet tab is announced as selected.
- **Translatable text.** Spoken text is in `strings.xml` so it can be translated.
- **No cost when off.** None of this runs unless an accessibility service is on.

**Checked:** I compared the accessibility tree for all four formats with what is on screen; it
is the same tree TalkBack reads.

**Not checked by hand:** TalkBack itself. On the emulator, injected touches and keys don't reach
TalkBack's touch exploration, so swiping through a document should be tried on a phone.

**Bug found and fixed:** a queued accessibility update could fire after the accessibility service
was switched off, and Android throws in that case.

## Tablets, foldables and resizing

Each format was opened, then the screen was changed twice:

1. To a 2560×1600 tablet at a different density, which makes Android rebuild the window.
2. To a 1080×1200 fold-style size.

All four formats came through.

- **Crash fixed.** When the window was rebuilt during rendering, the old engine thread queued
  work on a thread pool that was already shutting down, and the app crashed. The engine's queues
  now drop work after shutdown. This could also happen on a phone when the display-size setting
  changes.
- **Word on wide screens.** Text now stays in a centred column of at most 720 dp (about 100
  characters per line) instead of running across a 2,400 px screen.

## Release setup

- **Version:** 1.0.0 (version code 1).
- **Signing**
  - The release is signed from a git-ignored `keystore.properties` file when it exists.
  - Otherwise it is unsigned, which is what F-Droid wants.
  - `-PdebugSigned` signs with the debug key for local tests.
  - The release key itself still needs to be created; see below.
- **CPU types**
  - An APK holds arm64 only by default.
  - `bundleRelease` carries arm64, armv7 and x86_64; Play sends each phone only its own.
- **Dependency metadata:** the dependency-metadata block is turned off. Only Google can read it,
  and F-Droid rejects it.
- **Icon:** an adaptive icon (white page with a lightning bolt on blue), with a monochrome layer
  for Android 13 themed icons.
- **Sizes**

| Build | Size |
|---|---|
| Release APK, arm64 | 11,057,823 bytes |
| App bundle, 3 CPU types | 16,206,796 bytes |

## Privacy fixes found while writing the policy

- **Leftover copy.** When a sending app can only stream a file (not hand over a real one), the
  file was copied to the app's cache and never deleted. The copy is now deleted as soon as it is
  opened; the open handle keeps it readable until the document is closed.
- **Transfer to a new phone.** On Android 12+, `allowBackup="false"` does not stop
  device-to-device transfer. `data_extraction_rules.xml` now excludes everything from both cloud
  backup and transfer.

## Files added

- `README.md`: what the app is, how to build it, signing, license.
- `PRIVACY.md`: the privacy policy. Google Play needs it at a public URL.
- `fastlane/metadata/android/en-US/`: the store listing in the layout F-Droid reads. Google
  Play's listing can be filled from the same files.
  - title, short and full description, and the first changelog
  - the 512 px icon, made by `make_store_icon.py`
  - three phone screenshots of the synthetic test files

## Still to do before publishing (needs the owner)

1. **LICENSE.** Add the full AGPL-3.0 text, verbatim from gnu.org.
2. **Release key.** Create it yourself, for example
   `keytool -genkeypair -v -keystore release.jks -keyalg RSA -keysize 4096 -validity 10000 -alias fastdoc`.
   Keep it backed up: an app on Play can never change key without Play App Signing.
3. **Public repository.** Create it and push. The project isn't under git yet.
4. **F-Droid.**
   - Its main repository builds every app from source and allows dependencies only from trusted
     Maven repositories. MuPDF comes from Artifex's own Maven server, so the F-Droid recipe will
     probably have to build MuPDF from its source (as a "srclib").
   - The alternative is to start in a self-hosted F-Droid repository, or via IzzyOnDroid, which
     accepts prebuilt APKs.
5. **Google Play**
   - A developer account.
   - The privacy policy at a public URL.
   - The Data safety form: "no data collected or shared".
   - A 1024×500 feature graphic.
6. **Real devices:** test on a low-end phone, and try TalkBack by hand.
