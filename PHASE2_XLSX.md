# Phase 2a: spreadsheet grid for XLSX and CSV (2026-12-13)

Spreadsheets no longer go through MuPDF's text-only output. The app reads them itself and draws a real grid.

## How it works

| Part | File | Notes |
|---|---|---|
| File sniffing | `FileSource.kt` | Opens the shared file once and decides the type from its bytes. Asks the sender for the file name only for plain text (CSV/TSV), which saves a round trip. |
| Zip reading | `ZipReader.kt` | Reads the zip directory and streams single entries straight from the shared file. No copy and no temp files. |
| XLSX | `XlsxReader.kt` | Uses Android's built-in XML pull parser. Reads the workbook, shared strings, styles (fonts, fills, borders, alignment, wrap, indent, number formats), theme and indexed colours with tints, and sheets. Hidden sheets are skipped. Rows are streamed: 60 rows first, then 1,000 at a time. Formulas show the value Excel saved. |
| CSV/TSV | `CsvReader.kt` | Detects the separator (`,` `;` tab `\|`) and the encoding (BOM, UTF-8, else Windows-1251). Values stay exactly as typed: leading zeros are kept and numbers are right-aligned. Columns are sized to their content. |
| Number formats | `CellFormatter.kt` | Excel format codes: sections and conditions, `[Red]`-style colours, decimals, thousands, scaling commas, %, scientific, fractions, dates, 12/24-hour times, elapsed `[h]:mm`, currency tags, literal text, and the `@` text section. The decimal and grouping marks and the built-in short date follow the phone's language, as Excel follows the computer's. |
| Grid | `GridView.kt` | Uses real column widths and row heights, hidden rows and columns, fills, fonts, borders (thin, medium, thick, dashed, dotted, double, hair), merged cells, and text spilling into empty neighbours. Too-wide numbers show `####`. Frozen rows and columns stay put, but are dropped when they would cover more than 60% of the screen. Headers (column letters, row numbers) stay readable at any zoom. Sheet text is shrunk by about 15% because Excel's widths assume Calibri, which is narrower than the phone's font. |
| Screen | `ViewerActivity.kt` | Has sheet tabs, and tapping a cell shows its full text in a strip that can be selected and copied. Remembers the sheet, scroll position and zoom per file. |

Gestures: scrolling locks to one direction when the swipe is clearly vertical or horizontal; fling; pinch from 30% to 400%; double-tap switches between 100% and 200%. A sheet slightly wider than the screen (up to 1.33×) opens zoomed out to fit.

## Checked on the emulator (release build, x86_64)

| File | Tap to sheet on screen |
|---|---|
| Real participant list (4 sheets, 113 rows) | 0.29 s |
| Real 2-sheet list (41 rows) | 0.29 s |
| Test workbook, `make_test_xlsx.py` | 0.37 s |
| Test 50,000-row sheet | first rows 4–17 ms after the tab tap; all rows loaded in 0.45 s (release) / 1.2 s (debug) |
| Semicolon CSV, Windows-1251 Cyrillic | 0.2 s |

All format rows in `formats.xlsx` matched the expected column, including dates, euro, red negatives, fractions, elapsed time, booleans, errors, and the double-underline total. Also checked: merges, the hidden column and sheet, wrap, theme tint, borders, frozen panes, pinch and double-tap, tapping a cell, remembered sheet and position, and landscape.

Release APK for arm64: 10.98 MB (+30 KB). Still no permissions.

## Known limits

- Not shown: charts, images, comments, conditional formatting, data bars, and rich text runs inside one cell (the cell's own font applies to all of its text).
- Pattern fills are drawn as solid colour; gradient fills use their first colour.
- Text in a frozen column doesn't spill past the freeze line (Excel behaves the same).
- `.xls` (old binary) is still refused with a clear message. Some senders label CSV files as `application/vnd.ms-excel`; those don't list this app for now.
- Not tested on a physical phone yet.
