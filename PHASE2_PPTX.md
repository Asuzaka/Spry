# Phase 2c — PPTX slides

PowerPoint decks now render as real slides with Android's Canvas, replacing MuPDF's text-only
output. Slides are pages in the existing page viewer, so these come for free:

- fit-width scrolling, pinch and double-tap zoom with sharp tiles
- the `3 / 29` page counter and jump-to-page
- the remembered position per file
- landscape

## What's drawn

- **Slide, layout and master.**
  - Placeholders inherit position, shape, fill, outline and text styles. They are matched by
    `idx`, then by type, through slide → layout → master.
  - Master and layout decorations are drawn behind the slide, unless `showMasterSp="0"`.
  - Prompt text in empty placeholders is not shown.
- **Colours.**
  - Theme colours go through the master's colour map, with layout and slide overrides.
  - Supported colour types: `srgbClr`, `schemeClr` (including `phClr` from style references),
    `sysClr`, `prstClr`, `scrgbClr`, `hslClr`.
  - Supported adjustments: `lumMod`/`lumOff`, `tint`/`shade` (in linear light, as Office
    computes them), `satMod`, `alpha` and others.
- **Fills:** solid, linear and radial gradients, pictures, patterns (as a blended colour), group
  fill, and theme style references (`fillRef`, `lnRef`, `fontRef`, `bgRef`).
- **Backgrounds:** from the slide, layout or master; solid, gradient or picture.
- **Shapes**
  - About 75 preset shape names: rectangles, rounded and snipped corners, ellipses, triangles,
    diamonds, chevrons, arrows, stars, callouts, brackets, arcs, frames and the common flowchart
    shapes. A few (cloud, donut, pie, teardrop) are drawn as ellipses. Unknown presets fall back
    to a rectangle.
  - Custom outlines (`custGeom`: move, line, cubic and quadratic curves, arcs).
- **Lines:** width, dashes, connectors (straight, bent, curved) and arrowheads (triangle,
  stealth, arrow, oval, diamond in three sizes).
- **Groups:** nested groups with child coordinate spaces, rotation and flips.
- **Pictures**
  - Cropping (including negative crops), transparency and clipping to the shape.
  - Pictures are decoded at the size shown and cached.
  - Formats Android can't decode (EMF, WMF, TIFF) show as a grey box.
- **Text**
  - Insets, top/middle/bottom anchoring, no-wrap boxes, and vertical text (`vert`, `vert270`).
  - Alignment: left, centre, right and justified.
  - Paragraph indents and hanging indents, line spacing (percent or points), and space before
    and after.
  - Bullets (`buChar` with Wingdings and Symbol glyphs mapped to Unicode), automatic numbering
    (arabic, roman, letters, circled; period and parentheses forms), and bullet colour and size.
  - Character formatting: bold, italic, underline, strike, colour, highlight, superscript and
    subscript, letter spacing, all caps.
  - Slide-number fields show the real number.
- **Autofit.** The `normAutofit` font scale and line-spacing reduction from the file are applied.
  Android's fonts are not the deck's fonts, so text that still overflows a shrink-to-fit box is
  shrunk further, up to three steps.
- **Font width.** Fonts are mapped to Android's sans, serif and mono faces. Their width is
  corrected for common deck fonts so lines wrap where PowerPoint wraps them, for example Calibri
  at 0.9× and Times at 0.87×.
- **Tables**
  - Grid columns, row heights that grow with content, and cells spanning columns and rows.
  - Cell margins, anchoring, fills and borders.
  - Table styles from `tableStyles.xml`: whole table, banded rows and columns, first and last
    row and column, with text bold and colour.
  - PowerPoint's built-in styles are named but not stored in files. When a table names one,
    the renderer draws a Medium Style 2 look in the theme's first accent colour.
- **SmartArt:** drawn from the ready-made drawing PowerPoint saves with the diagram.
- **Charts** (and anything else without a picture fallback) show a pale box with a chart glyph.
  Embedded OLE objects show their preview picture.
- **Hidden slides** are skipped, the same as hidden sheets.

## Speed

Release build, x86_64 emulator, measured from the tap in Files to the first slide drawn:

| Deck | Slides | Deck opened | First slide drawn (from app start) |
|---|---|---|---|
| Course presentation (4.5 MB, pictures) | 6 | 82 ms (cold) | 275 ms |
| User guide (1.6 MB) | 29 | 22 ms | not captured |
| History deck (6.9 MB, large paintings) | 10 | 30–43 ms | 217–299 ms |
| `features.pptx` (synthetic) | 4 | 18 ms | 196 ms |

Preparing a slide takes 1–15 ms (and 3 ms for the 83-item table slide).

The arm64 release APK is 11,042,696 bytes, 32 KB more than after DOCX.

## How it works

- `XNode` is a small element tree. Slide parts are small, and placeholder and list-style
  inheritance needs lookups across parts. Prefixes are kept on attribute names, so `r:id` and
  `id` stay apart.
- `PptxDeck` reads `presentation.xml` once to get the slide size, the slide list and the default
  text style.
- Each slide is prepared on the engine thread the first time it's needed:
  - Its shapes are resolved through layout, master and theme into a flat list of items (shape,
    picture, text, placeholder).
  - Their text is laid out once with `StaticLayout`, in units of a quarter point.
  - The 12 most recent slides are kept.
- Drawing a page or a zoomed tile replays those items at the tile's scale, so zooming never
  lays text out again.

## Test file

`python make_test_pptx.py [outdir]` writes `features.pptx`. It contains:

- a master with a theme gradient background and a decoration bar
- placeholders inherited through the layout
- bullets, numbering and a Wingdings bullet
- preset shapes, a gradient, a dashed callout and a connector with an arrowhead
- a rotated group, a custom outline, vertical text, autofit and a cropped picture in an ellipse
- a hidden slide
- a table with a built-in style and a merged header
- a chart frame

## Known limits (v1)

- **Effects:** shadows, glow, reflection, soft edges and 3-D are not drawn.
- **Charts:** shown as a placeholder box.
- **Media:** video and audio show only their poster picture.
- **Tabs:** tab stops use Android's defaults.
- **Text boxes:** multiple columns are drawn as one column.
- **Fonts**
  - Fonts are approximated, so line breaks can differ slightly from PowerPoint's.
  - Embedded fonts and WordArt transforms are ignored.
- **Pictures:** EMF/WMF pictures, common in decks made by older Office versions, show as grey
  boxes.
- **Not shown:** speaker notes and comments.
- **Legacy format:** `.ppt` is still refused with a message.
