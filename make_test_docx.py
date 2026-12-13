"""Writes features.docx for testing the document view, using only the standard library.

  python make_test_docx.py [outdir]

Covers headings and styles, direct formatting, bulleted, numbered, nested and Cyrillic-lettered
lists, a table with borders, shading, a merged header and a vertical merge, an image, a footnote,
a hyperlink-styled run, a field result, a tracked insertion and deletion, a page break, and a
200-paragraph tail for scrolling.
"""
import os
import struct
import sys
import zipfile
import zlib

out = sys.argv[1] if len(sys.argv) > 1 else "."
os.makedirs(out, exist_ok=True)

W = 'xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" ' \
    'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" ' \
    'xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" ' \
    'xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" ' \
    'xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"'


def png(w, h):
    rows = b""
    for y in range(h):
        rows += b"\x00" + b"".join(bytes((int(255 * x / w), int(255 * y / h), 160)) for x in range(w))
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + \
        chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


def run(text, rpr=""):
    return f'<w:r>{"<w:rPr>" + rpr + "</w:rPr>" if rpr else ""}<w:t xml:space="preserve">{text}</w:t></w:r>'


def para(content, ppr=""):
    return f'<w:p>{"<w:pPr>" + ppr + "</w:pPr>" if ppr else ""}{content}</w:p>'


def cell(content, tcpr=""):
    return f'<w:tc><w:tcPr>{tcpr}</w:tcPr>{content}</w:tc>'


body = [
    para(run("Fast Doc Viewer test document"), '<w:pStyle w:val="Title"/>'),
    para(run("1. Headings and text"), '<w:pStyle w:val="Heading1"/>'),
    para(run("Normal text with ") + run("bold", "<w:b/>") + run(", ") + run("italic", "<w:i/>") + run(", ") +
         run("underline", '<w:u w:val="single"/>') + run(", ") + run("strike", "<w:strike/>") + run(", ") +
         run("red", '<w:color w:val="C00000"/>') + run(", ") + run("highlight", '<w:highlight w:val="yellow"/>') +
         run(", H") + run("2", '<w:vertAlign w:val="subscript"/>') + run("O, x") + run("2", '<w:vertAlign w:val="superscript"/>') +
         run(", ") + run("big", '<w:sz w:val="36"/>') + run(" and ") + run("Courier", '<w:rFonts w:ascii="Courier New" w:hAnsi="Courier New"/>') + run(".")),
    para(run("Justified Times New Roman paragraph in Uzbek and Russian: O‘zbekiston Respublikasi — Республика Узбекистан. "
             "This sentence is long enough to wrap over several lines so the justification and the first-line indent are visible.",
             '<w:rFonts w:ascii="Times New Roman" w:hAnsi="Times New Roman"/>'),
         '<w:jc w:val="both"/><w:ind w:firstLine="709"/>'),
    para(run("Centered"), '<w:jc w:val="center"/>'),
    para(run("Right aligned"), '<w:jc w:val="right"/>'),
    para(run("Shaded paragraph with a bottom border"), '<w:pBdr><w:bottom w:val="single" w:sz="8" w:color="2E74B5"/></w:pBdr><w:shd w:val="clear" w:fill="DEEAF6"/>'),
    para(run("A field shows its result: ") + '<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText> PAGE </w:instrText></w:r>'
         '<w:r><w:fldChar w:fldCharType="separate"/></w:r>' + run("7") + '<w:r><w:fldChar w:fldCharType="end"/></w:r>' +
         run(". Tracked: ") + '<w:ins w:id="1" w:author="a">' + run("inserted ") + '</w:ins><w:del w:id="2" w:author="a"><w:r><w:delText>deleted </w:delText></w:r></w:del>' +
         run("done. Footnote here") + '<w:r><w:rPr><w:rStyle w:val="FootnoteReference"/></w:rPr><w:footnoteReference w:id="1"/></w:r>' + run(".")),
    para(run("2. Lists"), '<w:pStyle w:val="Heading1"/>'),
]
for t, lvl in [("First bullet", 0), ("Second bullet", 0), ("Nested bullet", 1), ("Back to level one", 0)]:
    body.append(para(run(t), f'<w:numPr><w:ilvl w:val="{lvl}"/><w:numId w:val="1"/></w:numPr>'))
for t, lvl in [("Numbered one", 0), ("Numbered two", 0), ("Sub item a", 1), ("Sub item b", 1), ("Numbered three", 0)]:
    body.append(para(run(t), f'<w:numPr><w:ilvl w:val="{lvl}"/><w:numId w:val="2"/></w:numPr>'))
for t in ["Пункт а", "Пункт б", "Пункт в"]:
    body.append(para(run(t), '<w:numPr><w:ilvl w:val="0"/><w:numId w:val="3"/></w:numPr>'))

grid = "".join(f'<w:gridCol w:w="{w}"/>' for w in (2400, 2400, 2400, 2400))
hdr = '<w:shd w:val="clear" w:fill="1F3864"/>'
white = '<w:b/><w:color w:val="FFFFFF"/>'
rows = [
    "<w:tr>" + cell(para(run("Merged header across four columns", white), '<w:jc w:val="center"/>'), '<w:gridSpan w:val="4"/>' + hdr) + "</w:tr>",
    "<w:tr>" + "".join(cell(para(run(h, "<w:b/>")), '<w:shd w:val="clear" w:fill="D9E2F3"/>') for h in ["Region", "Q1", "Q2", "Note"]) + "</w:tr>",
    "<w:tr>" + cell(para(run("North (two rows)")), '<w:vMerge w:val="restart"/><w:vAlign w:val="center"/>') + cell(para(run("1 200"), '<w:jc w:val="right"/>')) +
    cell(para(run("1 350"), '<w:jc w:val="right"/>')) + cell(para(run("A longer note that wraps inside its narrow cell on a phone screen."))) + "</w:tr>",
    "<w:tr>" + cell(para(""), '<w:vMerge/>') + cell(para(run("900"), '<w:jc w:val="right"/>')) + cell(para(run("1 010"), '<w:jc w:val="right"/>')) + cell(para(run("—"))) + "</w:tr>",
    "<w:tr>" + cell(para(run("South"))) + cell(para(run("640"), '<w:jc w:val="right"/>')) + cell(para(run("700"), '<w:jc w:val="right"/>')) +
    cell(para(run("Bullet in a cell"), '<w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr>')) + "</w:tr>",
]
body += [
    para(run("3. Table"), '<w:pStyle w:val="Heading1"/>'),
    f'<w:tbl><w:tblPr><w:tblStyle w:val="TableGrid"/><w:tblW w:w="9600" w:type="dxa"/></w:tblPr><w:tblGrid>{grid}</w:tblGrid>{"".join(rows)}</w:tbl>',
    para(run("4. Image"), '<w:pStyle w:val="Heading1"/>'),
    para('<w:r><w:drawing><wp:inline><wp:extent cx="3810000" cy="1905000"/><wp:docPr id="1" name="p"/><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">'
         '<pic:pic><pic:blipFill><a:blip r:embed="rIdImg"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r>', '<w:jc w:val="center"/>'),
    para(run("Caption under the centered image", "<w:i/>"), '<w:jc w:val="center"/>'),
    para(run("After a page break"), '<w:pStyle w:val="Heading1"/><w:pageBreakBefore/>'),
]
for k in range(1, 201):
    body.append(para(run(f"Paragraph {k}. " + "Scrolling text to test long documents and the scroll thumb. " * (1 + k % 3))))
body.append('<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1134" w:right="850" w:bottom="1134" w:left="1701"/></w:sectPr>')

document = f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {W}><w:body>{"".join(body)}</w:body></w:document>'

styles = f'''<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles {W}>
<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:asciiTheme="minorHAnsi" w:hAnsiTheme="minorHAnsi"/><w:sz w:val="22"/></w:rPr></w:rPrDefault>
<w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="259" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults>
<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
<w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Title"/><w:basedOn w:val="Normal"/><w:pPr><w:spacing w:after="240"/></w:pPr><w:rPr><w:sz w:val="48"/><w:color w:val="1F3864"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="120"/></w:pPr><w:rPr><w:b/><w:sz w:val="32"/><w:color w:val="2E74B5"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="FootnoteText"><w:name w:val="footnote text"/><w:basedOn w:val="Normal"/><w:pPr><w:spacing w:after="0"/></w:pPr><w:rPr><w:sz w:val="18"/></w:rPr></w:style>
<w:style w:type="character" w:styleId="FootnoteReference"><w:name w:val="footnote reference"/><w:rPr><w:vertAlign w:val="superscript"/></w:rPr></w:style>
<w:style w:type="table" w:default="1" w:styleId="TableNormal"><w:name w:val="Normal Table"/></w:style>
<w:style w:type="table" w:styleId="TableGrid"><w:name w:val="Table Grid"/><w:basedOn w:val="TableNormal"/><w:pPr><w:spacing w:after="0" w:line="240" w:lineRule="auto"/></w:pPr>
<w:tblPr><w:tblBorders><w:top w:val="single" w:sz="4" w:color="auto"/><w:left w:val="single" w:sz="4" w:color="auto"/><w:bottom w:val="single" w:sz="4" w:color="auto"/><w:right w:val="single" w:sz="4" w:color="auto"/><w:insideH w:val="single" w:sz="4" w:color="auto"/><w:insideV w:val="single" w:sz="4" w:color="auto"/></w:tblBorders></w:tblPr></w:style>
</w:styles>'''

def lvl(i, fmt, text, left, font=None):
    rpr = f'<w:rPr><w:rFonts w:ascii="{font}" w:hAnsi="{font}"/></w:rPr>' if font else ""
    return f'<w:lvl w:ilvl="{i}"><w:start w:val="1"/><w:numFmt w:val="{fmt}"/><w:lvlText w:val="{text}"/><w:pPr><w:ind w:left="{left}" w:hanging="360"/></w:pPr>{rpr}</w:lvl>'

numbering = f'''<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:numbering {W}>
<w:abstractNum w:abstractNumId="0">{lvl(0, "bullet", "", 720, "Symbol")}{lvl(1, "bullet", "o", 1440, "Courier New")}</w:abstractNum>
<w:abstractNum w:abstractNumId="1">{lvl(0, "decimal", "%1.", 720)}{lvl(1, "lowerLetter", "%1.%2)", 1440)}</w:abstractNum>
<w:abstractNum w:abstractNumId="2">{lvl(0, "russianLower", "%1)", 720)}</w:abstractNum>
<w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num><w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num><w:num w:numId="3"><w:abstractNumId w:val="2"/></w:num>
</w:numbering>'''

footnotes = f'''<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:footnotes {W}>
<w:footnote w:type="separator" w:id="-1"><w:p><w:r><w:separator/></w:r></w:p></w:footnote>
<w:footnote w:id="1"><w:p><w:pPr><w:pStyle w:val="FootnoteText"/></w:pPr><w:r><w:rPr><w:rStyle w:val="FootnoteReference"/></w:rPr><w:footnoteRef/></w:r>{run(" The footnote text appears at the end of the document.")}</w:p></w:footnote>
</w:footnotes>'''

ct = '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="png" ContentType="image/png"/>
<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>'''
rels = '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>'''
doc_rels = '''<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
<Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/numbering" Target="numbering.xml"/>
<Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footnotes" Target="footnotes.xml"/>
<Relationship Id="rIdImg" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/image1.png"/></Relationships>'''

with zipfile.ZipFile(os.path.join(out, "features.docx"), "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("[Content_Types].xml", ct)
    z.writestr("_rels/.rels", rels)
    z.writestr("word/document.xml", document)
    z.writestr("word/_rels/document.xml.rels", doc_rels)
    z.writestr("word/styles.xml", styles)
    z.writestr("word/numbering.xml", numbering)
    z.writestr("word/footnotes.xml", footnotes)
    z.writestr("word/media/image1.png", png(200, 100))
print("wrote", os.path.join(out, "features.docx"))
