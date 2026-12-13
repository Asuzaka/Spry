"""Writes test spreadsheets for the grid viewer using only the standard library.

  python make_test_xlsx.py [outdir]

formats.xlsx  - number/date formats, fonts, fills, borders, merges, wrap, overflow, frozen panes,
                a hidden column and sheet, and a 50,000-row second sheet for streaming.
semicolon.csv - semicolon-separated, Windows-1251 (Cyrillic), quoted fields with line breaks.
"""
import os
import sys
import zipfile
from xml.sax.saxutils import escape

out = sys.argv[1] if len(sys.argv) > 1 else "."
os.makedirs(out, exist_ok=True)

CT = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
<Default Extension="xml" ContentType="application/xml"/>
<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
<Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
<Override PartName="/xl/worksheets/sheet3.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
<Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
</Types>"""

RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""

WB = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<workbookPr/><bookViews><workbookView activeTab="0"/></bookViews>
<sheets>
<sheet name="Formats" sheetId="1" r:id="rId1"/>
<sheet name="Secret" sheetId="3" state="hidden" r:id="rId3"/>
<sheet name="Big data" sheetId="2" r:id="rId2"/>
</sheets></workbook>"""

WB_RELS = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/>
<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="/xl/worksheets/sheet3.xml"/>
<Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
<Relationship Id="rId5" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>
</Relationships>"""

# Style indexes used below (cellXfs order):
# 0 default | 1 bold white on blue, centered (title) | 2 date 14 | 3 dd.mm.yyyy | 4 #,##0.00
# 5 0% | 6 euro | 7 0.00E+00 | 8 fraction | 9 red negatives | 10 h:mm AM/PM | 11 wrap, top
# 12 thin border box | 13 double bottom border, bold | 14 theme fill with tint, italic | 15 dashed border
# 16 [h]:mm:ss | 17 d mmmm yyyy | 18 text "@" with prefix | 19 header: bold, gray fill, bottom medium
STYLES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<numFmts count="8">
<numFmt numFmtId="164" formatCode="dd\\.mm\\.yyyy"/>
<numFmt numFmtId="165" formatCode="[$€-407]#,##0.00"/>
<numFmt numFmtId="166" formatCode="0.00;[Red]-0.00"/>
<numFmt numFmtId="167" formatCode="[h]:mm:ss"/>
<numFmt numFmtId="168" formatCode="d mmmm yyyy"/>
<numFmt numFmtId="169" formatCode="&quot;ID-&quot;@"/>
<numFmt numFmtId="170" formatCode="# ?/?"/>
<numFmt numFmtId="171" formatCode="0.00E+00"/>
</numFmts>
<fonts count="5">
<font><sz val="11"/><color theme="1"/><name val="Calibri"/></font>
<font><b/><sz val="14"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>
<font><b/><sz val="11"/><color theme="1"/><name val="Calibri"/></font>
<font><i/><sz val="11"/><color rgb="FF7030A0"/><name val="Calibri"/></font>
<font><u/><sz val="9"/><color indexed="10"/><name val="Calibri"/></font>
</fonts>
<fills count="5">
<fill><patternFill patternType="none"/></fill>
<fill><patternFill patternType="gray125"/></fill>
<fill><patternFill patternType="solid"><fgColor rgb="FF4472C4"/><bgColor indexed="64"/></patternFill></fill>
<fill><patternFill patternType="solid"><fgColor theme="9" tint="0.59999389629810485"/><bgColor indexed="64"/></patternFill></fill>
<fill><patternFill patternType="solid"><fgColor rgb="FFD9D9D9"/><bgColor indexed="64"/></patternFill></fill>
</fills>
<borders count="5">
<border><left/><right/><top/><bottom/><diagonal/></border>
<border><left style="thin"><color indexed="64"/></left><right style="thin"><color indexed="64"/></right><top style="thin"><color indexed="64"/></top><bottom style="thin"><color indexed="64"/></bottom><diagonal/></border>
<border><left/><right/><top/><bottom style="double"><color rgb="FF000000"/></bottom><diagonal/></border>
<border><left style="dashed"><color rgb="FFFF0000"/></left><right style="dashed"><color rgb="FFFF0000"/></right><top style="dashed"><color rgb="FFFF0000"/></top><bottom style="dashed"><color rgb="FFFF0000"/></bottom><diagonal/></border>
<border><left/><right/><top/><bottom style="medium"><color auto="1"/></bottom><diagonal/></border>
</borders>
<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
<cellXfs count="20">
<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyAlignment="1"><alignment horizontal="center" vertical="center"/></xf>
<xf numFmtId="14" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="164" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="4" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="9" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="165" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="171" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="170" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="166" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="18" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0" applyAlignment="1"><alignment vertical="top" wrapText="1"/></xf>
<xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0"/>
<xf numFmtId="4" fontId="2" fillId="0" borderId="2" xfId="0"/>
<xf numFmtId="0" fontId="3" fillId="3" borderId="0" xfId="0"/>
<xf numFmtId="0" fontId="4" fillId="0" borderId="3" xfId="0" applyAlignment="1"><alignment horizontal="right"/></xf>
<xf numFmtId="167" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="168" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="169" fontId="0" fillId="0" borderId="0" xfId="0"/>
<xf numFmtId="0" fontId="2" fillId="4" borderId="4" xfId="0" applyAlignment="1"><alignment horizontal="center"/></xf>
</cellXfs>
</styleSheet>"""

strings = []


def ss(text):
    if text not in strings:
        strings.append(text)
    return strings.index(text)


def cell(ref, value, style=0):
    s = f' s="{style}"' if style else ""
    if value is None:
        return f'<c r="{ref}"{s}/>'
    if isinstance(value, bool):
        return f'<c r="{ref}"{s} t="b"><v>{int(value)}</v></c>'
    if isinstance(value, (int, float)):
        return f'<c r="{ref}"{s}><v>{value}</v></c>'
    if isinstance(value, tuple) and value[0] == "inline":
        return f'<c r="{ref}"{s} t="inlineStr"><is><t>{escape(value[1])}</t></is></c>'
    if isinstance(value, tuple) and value[0] == "err":
        return f'<c r="{ref}"{s} t="e"><v>{value[1]}</v></c>'
    if isinstance(value, tuple) and value[0] == "formula":
        return f'<c r="{ref}"{s}><f>{escape(value[1])}</f><v>{value[2]}</v></c>'
    return f'<c r="{ref}"{s} t="s"><v>{ss(value)}</v></c>'


def row(r, cells, ht=None):
    h = f' ht="{ht}" customHeight="1"' if ht else ""
    return f'<row r="{r}"{h}>' + "".join(cells) + "</row>"


rows = [
    row(1, [cell("A1", "Grid test: formats, merges, frozen panes", 1)] + [cell(f"{c}1", None, 1) for c in "BCDEF"], ht=30),
    row(2, [cell(f"{c}2", t, 19) for c, t in zip("ABCDEFG", ["What", "Value", "Shown as", "", "", "", "Notes"])]),
    row(3, [cell("A3", "Date (built-in 14)"), cell("B3", 46004, 2), cell("C3", "phone's short date")]),
    row(4, [cell("A4", "Date dd.mm.yyyy"), cell("B4", 46004, 3), cell("C4", "13.12.2025")]),
    row(5, [cell("A5", "Long date"), cell("B5", 46004, 17), cell("C5", "13 December 2025")]),
    row(6, [cell("A6", "Thousands, 2 dp"), cell("B6", 1234567.891, 4), cell("C6", "1,234,567.89")]),
    row(7, [cell("A7", "Percent"), cell("B7", 0.256, 5), cell("C7", "26%")]),
    row(8, [cell("A8", "Euro"), cell("B8", 9876.5, 6), cell("C8", "€9,876.50")]),
    row(9, [cell("A9", "Scientific"), cell("B9", 123456789, 7), cell("C9", "1.23E+08")]),
    row(10, [cell("A10", "Fraction"), cell("B10", 3.75, 8), cell("C10", "3 3/4")]),
    row(11, [cell("A11", "Negative in red"), cell("B11", -42.5, 9), cell("C11", "-42.50 red")]),
    row(12, [cell("A12", "Time AM/PM"), cell("B12", 0.75, 10), cell("C12", "6:00 PM")]),
    row(13, [cell("A13", "Elapsed hours"), cell("B13", 1.5, 16), cell("C13", "36:00:00")]),
    row(14, [cell("A14", "General decimal"), cell("B14", 0.1 + 0.2), cell("C14", "0.3")]),
    row(15, [cell("A15", "General big"), cell("B15", 123456789012345), cell("C15", "1.23457E+14")]),
    row(16, [cell("A16", "Boolean"), cell("B16", True), cell("C16", "TRUE centered")]),
    row(17, [cell("A17", "Error"), cell("B17", ("err", "#DIV/0!")), cell("C17", "#DIV/0! centered")]),
    row(18, [cell("A18", "Formula (cached)"), cell("B18", ("formula", "SUM(B6:B8)", 1244444.391), 13), cell("C18", "bold, double underline")]),
    row(19, [cell("A19", "Text format"), cell("B19", "00042", 18), cell("C19", "ID-00042")]),
    row(20, [cell("A20", "Inline string"), cell("B20", ("inline", "inline ✓ Ўзбек тили")), cell("C20", "Unicode")]),
    row(21, [cell("A21", "Narrow number"), cell("B21", 123456789.123, 4), cell("C21", "fits or ####")]),
    row(23, [cell("A23", "This long text runs over the empty cells to its right until it meets a filled one"), cell("F23", "stop")]),
    row(24, [cell("A24", "Wrapped: a long sentence in a cell with wrap text on, so it breaks into several lines inside the cell.", 11), cell("B24", "Theme fill + tint, italic", 14), cell("D24", "dashed red", 15)], ht=60),
    row(26, [cell(f"{c}26", v, 12) for c, v in zip("ABCD", ["Boxed", 1, 2, 3])]),
    row(27, [cell(f"{c}27", v, 12) for c, v in zip("ABCD", ["cells", 4, 5, 6])]),
    row(29, [cell("A29", "Merged 2x3, centered", 1)] + [cell(f"{c}29", None, 1) for c in "BC"] + [cell("E29", "hidden col D →")]),
    row(30, [cell(f"{c}30", None, 1) for c in "ABC"]),
]
for r in range(32, 121):
    rows.append(row(r, [cell(f"A{r}", f"Row {r}"), cell(f"B{r}", r * 1.5, 4), cell(f"C{r}", 46000 + r, 3), cell(f"E{r}", f"col E {r}"), cell(f"H{r}", r)]))

sheet1 = f"""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<dimension ref="A1:H120"/>
<sheetViews><sheetView tabSelected="1" workbookViewId="0"><pane xSplit="1" ySplit="2" topLeftCell="B3" activePane="bottomRight" state="frozen"/></sheetView></sheetViews>
<sheetFormatPr defaultRowHeight="15"/>
<cols>
<col min="1" max="1" width="22" customWidth="1"/>
<col min="2" max="2" width="16" customWidth="1"/>
<col min="3" max="3" width="20" customWidth="1"/>
<col min="4" max="4" width="9" hidden="1" customWidth="1"/>
<col min="7" max="7" width="30" customWidth="1"/>
</cols>
<sheetData>{"".join(rows)}</sheetData>
<mergeCells count="2"><mergeCell ref="A1:F1"/><mergeCell ref="A29:C30"/></mergeCells>
</worksheet>"""

big_rows = [row(1, [cell(f"{c}1", t, 19) for c, t in zip("ABCDEF", ["#", "Name", "Amount", "Date", "Share", "Flag"])])]
for r in range(2, 50002):
    big_rows.append(row(r, [cell(f"A{r}", r - 1), cell(f"B{r}", ("inline", f"Item {r - 1}")), cell(f"C{r}", round((r * 37.77) % 10000, 2), 4),
                            cell(f"D{r}", 45000 + r % 900, 3), cell(f"E{r}", (r % 100) / 100, 5), cell(f"F{r}", r % 3 == 0)]))
sheet2 = f"""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<dimension ref="A1:F50001"/>
<sheetViews><sheetView workbookViewId="0"><pane ySplit="1" topLeftCell="A2" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews>
<sheetFormatPr defaultRowHeight="15"/>
<cols><col min="2" max="2" width="14" customWidth="1"/><col min="3" max="4" width="12" customWidth="1"/></cols>
<sheetData>{"".join(big_rows)}</sheetData>
</worksheet>"""

sheet3 = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>hidden</t></is></c></row></sheetData></worksheet>"""

sst = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>\n<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">' + \
      "".join(f'<si><t xml:space="preserve">{escape(s)}</t></si>' for s in strings) + "</sst>"

with zipfile.ZipFile(os.path.join(out, "formats.xlsx"), "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("[Content_Types].xml", CT)
    z.writestr("_rels/.rels", RELS)
    z.writestr("xl/workbook.xml", WB)
    z.writestr("xl/_rels/workbook.xml.rels", WB_RELS)
    z.writestr("xl/styles.xml", STYLES)
    z.writestr("xl/sharedStrings.xml", sst)
    z.writestr("xl/worksheets/sheet1.xml", sheet1)
    z.writestr("xl/worksheets/sheet2.xml", sheet2)
    z.writestr("xl/worksheets/sheet3.xml", sheet3)

csv = 'Номер;Название;Сумма;Комментарий\r\n1;Яблоки;1 250,50;"многострочный\r\nкомментарий"\r\n2;Груши;007;"с ""кавычками"""\r\n3;Сливы;-12,5;\r\n'
with open(os.path.join(out, "semicolon.csv"), "wb") as f:
    f.write(csv.encode("cp1251"))
print("wrote", os.path.join(out, "formats.xlsx"), "and semicolon.csv")
