"""Make small synthetic test files with the standard library only."""
import sys, zipfile, os

out = sys.argv[1]
os.makedirs(out, exist_ok=True)

# ---------- PDF: 30 pages of text ----------
def make_pdf(path, pages=30):
    objs = []
    def add(b):
        objs.append(b); return len(objs)
    font = add(b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    pages_id = len(objs) + 1 + 2 * pages  # placeholder index computed below
    kids = []
    content_ids = []
    for i in range(pages):
        lines = [f"BT /F1 28 Tf 72 760 Td (Test page {i+1} of {pages}) Tj ET"]
        for j in range(30):
            lines.append(f"BT /F1 11 Tf 72 {720 - j*20} Td (Line {j+1}: The quick brown fox jumps over the lazy dog. 0123456789) Tj ET")
        stream = "\n".join(lines).encode()
        content_ids.append(add(b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"\nendstream"))
        kids.append(None)
    page_ids = []
    for i in range(pages):
        page_ids.append(add(b"PAGE%d" % i))
    pages_obj = add(b"")
    for i, pid in enumerate(page_ids):
        objs[pid-1] = (b"<< /Type /Page /Parent %d 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 %d 0 R >> >> /Contents %d 0 R >>"
                       % (pages_obj, font, content_ids[i]))
    objs[pages_obj-1] = b"<< /Type /Pages /Kids [%s] /Count %d >>" % (b" ".join(b"%d 0 R" % p for p in page_ids), pages)
    catalog = add(b"<< /Type /Catalog /Pages %d 0 R >>" % pages_obj)
    data = bytearray(b"%PDF-1.4\n")
    offsets = []
    for n, o in enumerate(objs, 1):
        offsets.append(len(data))
        data += b"%d 0 obj\n" % n + o + b"\nendobj\n"
    xref = len(data)
    data += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objs) + 1)
    for off in offsets:
        data += b"%010d 00000 n \n" % off
    data += b"trailer\n<< /Size %d /Root %d 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objs) + 1, catalog, xref)
    open(path, "wb").write(data)

make_pdf(os.path.join(out, "sample.pdf"))

CT = "[Content_Types].xml"
RELS_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
OFFDOC = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument"

def write_zip(path, files):
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr(CT, files.pop(CT))
        for k, v in files.items():
            z.writestr(k, v)

# ---------- DOCX ----------
W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
paras = []
paras.append(f'<w:p><w:pPr><w:jc w:val="center"/></w:pPr><w:r><w:rPr><w:b/><w:sz w:val="40"/></w:rPr><w:t>Quarterly Report</w:t></w:r></w:p>')
for i in range(40):
    paras.append(f'<w:p><w:r><w:t xml:space="preserve">Paragraph {i+1}. This is normal body text with </w:t></w:r><w:r><w:rPr><w:b/></w:rPr><w:t xml:space="preserve">bold words</w:t></w:r><w:r><w:t xml:space="preserve"> and </w:t></w:r><w:r><w:rPr><w:i/><w:color w:val="C00000"/></w:rPr><w:t>red italics</w:t></w:r><w:r><w:t xml:space="preserve"> so we can judge how MuPDF lays out a simple Word document across several pages.</w:t></w:r></w:p>')
    if i == 5:
        rows = "".join(
            "<w:tr>" + "".join(f'<w:tc><w:tcPr><w:tcW w:w="2000" w:type="dxa"/></w:tcPr><w:p><w:r><w:t>{"Region" if r == 0 and c == 0 else ("Q"+str(c) if r == 0 else (["North","South","East","West"][r-1] if c == 0 else str(100*r+c)))}</w:t></w:r></w:p></w:tc>' for c in range(5)) + "</w:tr>"
            for r in range(5))
        paras.append(f'<w:tbl><w:tblPr><w:tblBorders><w:top w:val="single" w:sz="4"/><w:left w:val="single" w:sz="4"/><w:bottom w:val="single" w:sz="4"/><w:right w:val="single" w:sz="4"/><w:insideH w:val="single" w:sz="4"/><w:insideV w:val="single" w:sz="4"/></w:tblBorders></w:tblPr>{rows}</w:tbl>')
write_zip(os.path.join(out, "sample.docx"), {
    CT: '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>',
    "_rels/.rels": f'<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="{RELS_NS}"><Relationship Id="rId1" Type="{OFFDOC}" Target="word/document.xml"/></Relationships>',
    "word/_rels/document.xml.rels": f'<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="{RELS_NS}"></Relationships>',
    "word/document.xml": f'<?xml version="1.0" encoding="UTF-8"?><w:document xmlns:w="{W}"><w:body>{"".join(paras)}<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440"/></w:sectPr></w:body></w:document>',
})

# ---------- XLSX ----------
S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
def col(c):
    return chr(ord("A") + c)
rows = []
hdr = ["Date", "Product", "Units", "Price", "Total", "Region"]
rows.append('<row r="1">' + "".join(f'<c r="{col(c)}1" t="inlineStr"><is><t>{h}</t></is></c>' for c, h in enumerate(hdr)) + "</row>")
for r in range(2, 202):
    cells = [f'<c r="A{r}" t="inlineStr"><is><t>2026-{(r%12)+1:02d}-{(r%28)+1:02d}</t></is></c>',
             f'<c r="B{r}" t="inlineStr"><is><t>Product {r%17}</t></is></c>',
             f'<c r="C{r}"><v>{r*3%97}</v></c>',
             f'<c r="D{r}"><v>{(r%13)+0.99}</v></c>',
             f'<c r="E{r}"><f>C{r}*D{r}</f><v>{(r*3%97)*((r%13)+0.99):.2f}</v></c>',
             f'<c r="F{r}" t="inlineStr"><is><t>{["North","South","East","West"][r%4]}</t></is></c>']
    rows.append(f'<row r="{r}">' + "".join(cells) + "</row>")
write_zip(os.path.join(out, "sample.xlsx"), {
    CT: '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>',
    "_rels/.rels": f'<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="{RELS_NS}"><Relationship Id="rId1" Type="{OFFDOC}" Target="xl/workbook.xml"/></Relationships>',
    "xl/workbook.xml": f'<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="{S}" xmlns:r="{R}"><sheets><sheet name="Sales" sheetId="1" r:id="rId1"/></sheets></workbook>',
    "xl/_rels/workbook.xml.rels": f'<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="{RELS_NS}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>',
    "xl/worksheets/sheet1.xml": f'<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="{S}"><sheetData>{"".join(rows)}</sheetData></worksheet>',
})

# ---------- PPTX: 3 slides with a title and bullet text ----------
P = "http://schemas.openxmlformats.org/presentationml/2006/main"
A = "http://schemas.openxmlformats.org/drawingml/2006/main"
def sp(i, name, x, y, cx, cy, text, size):
    return (f'<p:sp><p:nvSpPr><p:cNvPr id="{i}" name="{name}"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>'
            f'<p:spPr><a:xfrm><a:off x="{x}" y="{y}"/><a:ext cx="{cx}" cy="{cy}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>'
            f'<p:txBody><a:bodyPr/><a:lstStyle/>' + "".join(f'<a:p><a:r><a:rPr lang="en-US" sz="{size}"/><a:t>{t}</a:t></a:r></a:p>' for t in text) + '</p:txBody></p:sp>')
def slide(n):
    tree = (f'<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>'
            + sp(2, "Title", 457200, 274638, 8229600, 1143000, [f"Slide {n}: Project status"], 4000)
            + sp(3, "Body", 457200, 1600200, 8229600, 4525963, ["First bullet point", "Second bullet point", "Third bullet with more words in it"], 2400))
    return f'<?xml version="1.0" encoding="UTF-8"?><p:sld xmlns:p="{P}" xmlns:a="{A}" xmlns:r="{R}"><p:cSld><p:spTree>{tree}</p:spTree></p:cSld></p:sld>'
files = {
    CT: '<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>'
        + "".join(f'<Override PartName="/ppt/slides/slide{n}.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>' for n in (1, 2, 3)) + '</Types>',
    "_rels/.rels": f'<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="{RELS_NS}"><Relationship Id="rId1" Type="{OFFDOC}" Target="ppt/presentation.xml"/></Relationships>',
    "ppt/presentation.xml": f'<?xml version="1.0" encoding="UTF-8"?><p:presentation xmlns:p="{P}" xmlns:a="{A}" xmlns:r="{R}"><p:sldIdLst>' + "".join(f'<p:sldId id="{255+n}" r:id="rId{n}"/>' for n in (1, 2, 3)) + '</p:sldIdLst><p:sldSz cx="9144000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>',
    "ppt/_rels/presentation.xml.rels": f'<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="{RELS_NS}">' + "".join(f'<Relationship Id="rId{n}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide{n}.xml"/>' for n in (1, 2, 3)) + '</Relationships>',
}
for n in (1, 2, 3):
    files[f"ppt/slides/slide{n}.xml"] = slide(n)
write_zip(os.path.join(out, "sample.pptx"), files)

# Same PDF with no extension, to test sniffing when the name and type say nothing.
import shutil
shutil.copy(os.path.join(out, "sample.pdf"), os.path.join(out, "noext_pdf"))
print("ok", sorted(os.listdir(out)))
