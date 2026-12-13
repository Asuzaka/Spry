# Phase 0 results (2026-12-12)

## Setup

- MuPDF Android package: `com.artifex.mupdf:fitz:1.28.5`, from `https://maven.ghostscript.com`. License AGPL, no other dependencies, minSdk 21.
- App: Kotlin with plain Android Views (no Compose and no AndroidX), minSdk 26, targetSdk 36. Built with AGP 8.13.0, Kotlin 2.2.20 and Gradle 8.14.3.
- The app requests no permissions; `aapt2 dump permissions` lists none.

## APK size (release, R8 + resource shrinking, arm64-v8a only)

| | Size |
|---|---|
| APK | 10.9 MB |
| MuPDF native library (stored uncompressed, as Android prefers) | 10.8 MB |
| Our code (`classes.dex`) | 51 KB compressed |

The MuPDF library compresses to about 5.5 MB, so a store download should be roughly that size.

## Reading the file

MuPDF reads straight from the file descriptor in the intent through a `SeekableInputStream`, so no copy is needed. The app copies to cache only when the sender hands over a pipe instead of a file. Every test file came from the Files app as a regular file (`access=fd`).

## Cold start (emulator, not a real phone)

This was measured on an x86_64 Android 16 emulator, from the tap in the Files app to the first page drawn ("Fully drawn" in logcat). The app was force-stopped before each run.

| File | Tap to first page |
|---|---|
| PDF, 30 pages (3 runs after the first) | 583 / 470 / 472 ms |
| PDF with no file extension | 486 ms |
| DOCX, 3 pages | 804 ms |
| XLSX | 1070 ms (single run) |
| PPTX | 481 ms |

The very first launch after install took 1.25 s. Inside the app, opening a PDF took 60–170 ms and rendering page 1 took 18–47 ms. A real low-end phone is needed for numbers that mean anything.

## Office output from MuPDF: not good enough

The test files were small synthetic ones, made by `make_samples.py` with the standard library only.

- **DOCX:** only plain text survives. Bold, italics, colour, heading size and alignment are lost, and a table becomes one cell per line. MuPDF also refused a DOCX that lacked `word/_rels/document.xml.rels`, which Word always writes.
- **XLSX:** columns of numbers with no grid and no header row. Inline text cells disappeared. Real Excel files usually use shared strings, so that part may behave differently.
- **PPTX:** all three slides became one page of plain text, with no slide shapes and no title sizes.

**Conclusion:** keep MuPDF for PDF. For DOCX, XLSX and PPTX, MuPDF only extracts text, so each needs its own renderer. Confirm this on real files in `samples/` before building them.

## Real files (14 in `samples/`, same emulator)

Every file opened, and the time from tap to first page was 0.36–0.69 s.

| Format | Files | Result |
|---|---|---|
| PDF | 7: text PDFs, book-length PDFs up to 262 pages, phone-photographed scans up to 12 MB | **Correct.** Layout, fonts, Cyrillic and scanned images all render properly. Page 1 renders in 12–185 ms. |
| DOCX | 2 | **Text only.** No bold, sizes or centring. A form laid out as a table becomes alternating label and value lines. A 52-page thesis is readable, but the form is hard to follow. |
| XLSX | 2 | **Partly usable.** Columns line up and headers show. There are no gridlines, dates appear as serial numbers (for example 32377), columns past the page width are cut off, and sheets just run on one after another. |
| PPTX | 3 | **Not usable as slides.** Only the text survives, with no images, shapes or slide boundaries. One deck came out as a single page. |

**Decision:** MuPDF for PDF. DOCX, XLSX and PPTX each need their own renderer; XLSX is the cheapest win, and PPTX is the furthest from usable. Until those exist, MuPDF's text output can serve as a fallback.

The sample files contain personal data. `samples/` is in `.gitignore` and must stay out of the public repository.

## Not yet tested

- Password-protected PDFs: the prompt is in the code, but there was no test file.
- A physical phone, and especially a low-end one.
- Legacy `.doc/.xls/.ppt`: these are detected and shown a clear error, which is intended for now.
