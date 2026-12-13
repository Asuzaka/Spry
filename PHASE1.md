# Phase 1: PDF viewer (2026-12-13)

## What works

| Feature | How | Checked on the emulator |
|---|---|---|
| Continuous vertical scroll with fling | Custom `DocumentView`; pages stacked at fit-width | 262-page book; 8 fast swipes landed on page 66 with pages drawn |
| Pinch zoom (1×–6×) | `ScaleGestureDetector`; zooms around the fingers | Text and scans sharp at ~2.5× |
| Double-tap zoom | Toggles 1× ↔ 2.5× around the tap, animated | Yes |
| Sharp zoom without huge bitmaps | Whole-page bitmap (max 1440 px wide, max 4 MP), plus 512 px tiles at the current zoom drawn on top; the previous zoom's tiles stay underneath until new ones arrive | Yes, no visible seams |
| Fast first page | Quick 35% preview of the first visible page, then the sharp page | See timings |
| Page box `3 / 120` | Tap the number, type a page, press Go | Jumped to page 100 |
| Remember position | Page, position on the page, zoom; stored locally under a content fingerprint (size + CRC of the first and last 64 KB), never the file name; the oldest entries are pruned past 300 | Reopening returned to page 100 |
| Dark mode | Follows the system for the bar, background and dialogs; pages stay as printed | Yes |
| Rotation | Keeps the page and position; wide screens use tiles | Landscape sharp |
| Password PDFs | Prompt, retry on a wrong password, Cancel closes | RC4 test file from `make_encrypted_pdf.py` (password `test`) |
| Error screen | Separate messages for old Office formats, no access / file gone, and damaged or unsupported files | Not shown in a test (no bad file used) |
| Memory | Byte-capped caches; off-screen pages freed when the system runs low; one MuPDF thread with a "most urgent first" queue, stale requests dropped | — |

## Timings (x86_64 emulator, Android 16, tap in the Files app to the page on screen)

| File | First page | Sharp page |
|---|---|---|
| 262-page scanned book, first launch after install | 855 ms | 1070 ms |
| Same book, reopened (lands on page 100) | 356 ms | 420 ms |
| 9-page text PDF | 307 ms | 307 ms |
| 3-page phone-photo scan | 303 ms | 388 ms |

Frame stats over 8 flings: 0.4% janky frames, median frame 19 ms (the emulator's GPU dominates; a real phone is needed).

## Size

Release APK for arm64: 10.9 MB (unchanged; still no permissions).

## Not done / known limits

- Not tested on a physical phone yet.
- A page box entry outside the range jumps to the first or last page instead of showing an error.
- No in-document search, text selection or links (out of scope for now).
- Very tall pages (over 4 MP at fit-width) look soft until zoomed in.
- Office formats still go through MuPDF's text-only output (Phase 2).
