# Spry

A free, open-source document viewer for Android that does one thing: when someone sends you a
file, you tap it, pick **Spry** in "Open with", and it's on screen at once.

- **Formats:** PDF, Word (`.docx`, `.doc`), Excel (`.xlsx`, `.xls`, `.csv`, `.tsv`), PowerPoint
  (`.pptx`, `.ppt`), EPUB, and plain text.
- **No permissions at all.** It has no internet access, so nothing you open ever leaves the phone.
- **Nothing else:** no ads, no accounts, no tracking, no in-app purchases.
- **Viewer only:** no editing, file browsing or cloud.

## What it does

- **Opening**
  - First page on screen in about 0.3 s after the tap (release build, emulator).
  - Files sent with the wrong type, as messengers often do, are recognised from their contents.
- **Reading**
  - PDF, EPUB, Word and PowerPoint pages scroll in one continuous column, with pinch and
    double-tap zoom. Zoomed-in pages are redrawn sharp in tiles.
  - Word documents are laid out on real pages, as Word prints them: the document's own page size
    and margins (A4 when it has none), with fonts, colours, lists, tables and pictures. Zooming
    scales the page; the text is never re-wrapped to the screen.
  - Excel sheets show as a real grid: number and date formats, merged cells, frozen panes,
    colours and borders, and sheet tabs. Tap a cell to see its full value.
  - PowerPoint slides are drawn natively: themes, layouts, shapes, gradients, pictures, tables,
    bullets and SmartArt.
  - Old Office 97–2003 files (`.doc`, `.xls`, `.ppt`) open the same way as the new formats.
- **Navigation**
  - Tap the page number in the top bar to jump to a page.
  - The app remembers the page and zoom for each file.
- **Display:** follows the system dark mode; works in landscape and in split screen, on tablets
  and on foldables.
- **Password-protected PDFs:** the app asks for the password. Password-protected Office files get
  a clear message.
- **Screen readers:** TalkBack can read the text of PDF pages, Word paragraphs, slides and
  spreadsheet cells.
- **Errors:** damaged files, and Office files older than 97, get a clear message instead of a
  crash.

## Building

You need JDK 17 or newer (Android Studio's bundled JDK works) and the Android SDK.

```
./gradlew assembleRelease            # unsigned APK, arm64 only
./gradlew assembleRelease -Pabis=x86_64 -PdebugSigned   # for the emulator, installable
./gradlew bundleRelease              # app bundle for Google Play (arm64, armv7, x86_64)
```

Release builds are signed only when a `keystore.properties` file exists in the project root.
That file is git-ignored and must never be committed:

```
storeFile=/path/to/release.jks
storePassword=…
keyAlias=…
keyPassword=…
```

### Test files

The scripts in `tools/` write synthetic documents that exercise the renderers. They contain no real data.

- `make_test_docx.py` writes a Word document.
- `make_test_xlsx.py` writes a workbook.
- `make_test_pptx.py` writes a slide deck.
- `make_encrypted_pdf.py` writes a password-protected PDF.
- `make_samples.py` writes one small PDF, Word, Excel and PowerPoint file.
- `make_store_icon.py` draws the 512 px store icon.

## How it's built

- Kotlin with plain Android views. There are no AndroidX, Compose or other UI libraries, so
  start-up has little to load.
- PDF and EPUB are rendered by [MuPDF](https://mupdf.com) through its official Android library.
- Word, Excel and PowerPoint files are read by the app's own code.
  - It reads straight from the zip container, without copying the file.
  - It streams the XML.
  - It draws with Android's Canvas.
- All rendering happens on a background thread. The screen only ever asks for what is visible,
  most urgent first.

## Privacy

See [PRIVACY.md](PRIVACY.md). In short: the app collects nothing and cannot connect to the
internet.

## License

Spry is free software under the **GNU Affero General Public License v3.0 or later**.
It uses MuPDF, © Artifex Software, Inc., which is licensed under the same AGPL. See
[LICENSE](LICENSE).
