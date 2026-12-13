# Phase 2b — DOCX reader

DOCX files open in their own reflowing reader. It uses no MuPDF and no WebView. Text wraps to the
screen width, so nothing needs horizontal panning except tables that are too wide to fit.

## What's supported

- **Text**
  - Paragraph and character styles, including `basedOn` chains, document defaults and theme fonts.
  - Direct formatting: bold, italic, underline, strike, colour, highlight and shading, sub- and
    superscript, size, and the font family (shown as sans, serif or mono).
  - Alignment: left, centre, right and justified.
  - Left, right, first-line and hanging indents (indents shrink inside narrow table cells).
  - Spacing before and after paragraphs, contextual spacing and line spacing.
  - Paragraph shading and top/bottom borders.
- **Lists:** bullets (Symbol and Wingdings glyphs mapped), decimal, roman, letters, and Cyrillic
  `russianLower`/`russianUpper`. Multi-level labels like `2.a)` and `numId` overrides work.
- **Tables**
  - Grid widths, `gridSpan` and `vMerge`.
  - Cell fill and vertical alignment.
  - Borders: per cell, from the table, or from the table style (including the default table style),
    with single and double lines.
  - Paragraph spacing from the table style.
  - Nested tables.
  - Tables wider than the screen are squeezed to fit, down to a minimum column width; beyond that
    the reader pans sideways.
- **Images:** inline DrawingML and VML pictures.
  - They are decoded on their own thread, downsampled to the width shown, and cached in an LRU cache
    holding about 1/6 of the heap.
  - Until a picture is decoded, a grey box holds its place.
- **Other content**
  - Text boxes are shown after their paragraph.
  - Footnotes and endnotes appear as superscript numbers, with the notes listed at the end.
  - Fields show their result.
  - Tracked insertions are shown and tracked deletions hidden.
  - Equations are shown as plain text.
  - Page breaks (`w:br type=page` and `pageBreakBefore`) show as a grey band.
- **Reading**
  - Pinch reflows the text at a new size (0.6×–3×); double tap switches between 1× and 1.5×.
  - Fling scrolling.
  - On documents longer than three screens, a scroll thumb appears that can be dragged.
  - The position and text size are remembered per file (by block index, so they survive reflow).
  - Landscape works.

## How it's fast

- `DocxReader` streams `document.xml` with a pull parser. The first 40 blocks go to the screen
  before the rest is read; the rest follows in chunks of 400.
- `FlowView` lays out only what is on screen. Everything else gets an estimated height, then real
  layout runs in slices of about 6 ms between frames. The scroll position is anchored to a block, so
  estimates becoming exact never make the page jump.

## Timings

Release build, x86_64 emulator, measured from the tap in Files:

| File | First text drawn | Whole document parsed |
|---|---|---|
| Thesis summary, 1 MB, about 60 pages (cold start) | 340 ms | 237 ms after open |
| Same file (warm start) | 159 ms | 199 ms |
| `features.docx` (synthetic test file) | 191 ms | 57 ms |
| One-page CV with tables | 147 ms | 60 ms |

The arm64 release APK is 11,009,928 bytes, 33 KB more than after Phase 2a.

## Test file

`python make_test_docx.py [outdir]` writes `features.docx`. It contains styles, all the list
kinds, a table with a merged header and a vertical merge, an image, a footnote, a field, tracked
changes, a page break and 200 paragraphs to scroll through.

## Known limits (v1)

- Floating shapes and anchored pictures are placed inline, and text does not wrap around them.
- Tab stops become a wide space, so dotted table-of-contents leaders are not drawn.
- Headers, footers, comments and section columns are not shown.
- Charts and SmartArt don't render.
- Font families are approximated by Android's sans, serif and mono fonts. Embedded fonts are
  ignored.
- Text search and selection are not implemented yet (the same as for sheets).
- `.doc` (legacy Word) is still refused with a message.
