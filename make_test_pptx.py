"""Writes features.pptx for testing the slide renderer, using only the standard library.

  python make_test_pptx.py [outdir]

Slide 1: title and subtitle placeholders, a theme gradient background from the master.
Slide 2: bullets at two levels, automatic numbering (1. 2. 3. and a) b)), a slide-number field.
Slide 3: preset shapes (rounded rectangle, ellipse, chevron, arrow, star, callout) with solid and
         gradient fills, dashed outlines, a connector with an arrowhead, a rotated group, a custom
         outline, vertical text and a cropped picture.
Slide 4: hidden (must not appear).
Slide 5: a table using a built-in style the file doesn't define, a merged header, and a chart frame.
"""
import os
import struct
import sys
import zipfile
import zlib

out = sys.argv[1] if len(sys.argv) > 1 else "."
os.makedirs(out, exist_ok=True)

NS = ('xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" '
      'xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" '
      'xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"')
HDR = '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/"
EMU = 12700  # per point


def png(w, h):
    rows = b""
    for y in range(h):
        rows += b"\x00" + b"".join(bytes((int(255 * x / w), 120, int(255 * y / h))) for x in range(w))
    def chunk(t, d):
        return struct.pack(">I", len(d)) + t + d + struct.pack(">I", zlib.crc32(t + d) & 0xffffffff)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + \
        chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


def rels(items):
    body = "".join(f'<Relationship Id="{i}" Type="{REL}{t}" Target="{target}"/>' for i, t, target in items)
    return f'{HDR}<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">{body}</Relationships>'


def xfrm(x, y, w, h, extra=""):
    return f'<a:xfrm{extra}><a:off x="{x * EMU}" y="{y * EMU}"/><a:ext cx="{w * EMU}" cy="{h * EMU}"/></a:xfrm>'


_id = [10]


def nid():
    _id[0] += 1
    return _id[0]


def sp(name, x, y, w, h, geom="rect", fill="", line="", text="", body="", ph="", xextra="", av=""):
    nv = f'<p:nvSpPr><p:cNvPr id="{nid()}" name="{name}"/><p:cNvSpPr/><p:nvPr>{ph}</p:nvPr></p:nvSpPr>'
    geo = f'<a:prstGeom prst="{geom}"><a:avLst>{av}</a:avLst></a:prstGeom>' if geom else ""
    sppr = f'<p:spPr>{xfrm(x, y, w, h, xextra) if w else ""}{geo}{fill}{line}</p:spPr>'
    tx = f'<p:txBody><a:bodyPr {body}/><a:lstStyle/>{text}</p:txBody>' if text else ""
    return f'<p:sp>{nv}{sppr}{tx}</p:sp>'


def para(runs, ppr=""):
    return f'<a:p>{"<a:pPr " + ppr + "/>" if ppr and not ppr.startswith("<") else ""}{ppr if ppr.startswith("<") else ""}{runs}</a:p>'


def run(t, rpr=""):
    return f'<a:r><a:rPr lang="en-US" {rpr}/><a:t>{t}</a:t></a:r>'


def solid(hexv):
    return f'<a:solidFill><a:srgbClr val="{hexv}"/></a:solidFill>'


def scheme(name, mods=""):
    return f'<a:solidFill><a:schemeClr val="{name}">{mods}</a:schemeClr></a:solidFill>'


def ln(w, fill, extra=""):
    return f'<a:ln w="{int(w * EMU)}">{fill}{extra}</a:ln>'


def slide(tree, extra_root="", bg=""):
    return (f'{HDR}<p:sld {NS}{extra_root}><p:cSld>{bg}<p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>'
            f'<p:grpSpPr/>{tree}</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>')


# ---------------------------------------------------------------- theme, master, layout

theme = f'''{HDR}<a:theme {NS} name="Test"><a:themeElements>
<a:clrScheme name="Test"><a:dk1><a:sysClr val="windowText" lastClr="000000"/></a:dk1><a:lt1><a:sysClr val="window" lastClr="FFFFFF"/></a:lt1>
<a:dk2><a:srgbClr val="1F3864"/></a:dk2><a:lt2><a:srgbClr val="E7E6E6"/></a:lt2><a:accent1><a:srgbClr val="4472C4"/></a:accent1>
<a:accent2><a:srgbClr val="ED7D31"/></a:accent2><a:accent3><a:srgbClr val="A5A5A5"/></a:accent3><a:accent4><a:srgbClr val="FFC000"/></a:accent4>
<a:accent5><a:srgbClr val="5B9BD5"/></a:accent5><a:accent6><a:srgbClr val="70AD47"/></a:accent6><a:hlink><a:srgbClr val="0563C1"/></a:hlink>
<a:folHlink><a:srgbClr val="954F72"/></a:folHlink></a:clrScheme>
<a:fontScheme name="Test"><a:majorFont><a:latin typeface="Calibri Light"/><a:ea typeface=""/><a:cs typeface=""/></a:majorFont>
<a:minorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:minorFont></a:fontScheme>
<a:fmtScheme name="Test"><a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
<a:solidFill><a:schemeClr val="phClr"><a:tint val="50000"/></a:schemeClr></a:solidFill><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst>
<a:lnStyleLst><a:ln w="6350"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln><a:ln w="12700"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln>
<a:ln w="19050"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle>
<a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst>
<a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill>
<a:gradFill><a:gsLst><a:gs pos="0"><a:schemeClr val="phClr"><a:tint val="15000"/></a:schemeClr></a:gs><a:gs pos="100000"><a:schemeClr val="phClr"><a:tint val="45000"/></a:schemeClr></a:gs></a:gsLst><a:lin ang="5400000" scaled="0"/></a:gradFill>
<a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>'''


def lvl(n, size, mar, bu=True, extra=""):
    b = '<a:buFont typeface="Arial"/><a:buChar char="•"/>' if bu else "<a:buNone/>"
    return (f'<a:lvl{n}pPr marL="{mar * EMU}" indent="{-18 * EMU if bu else 0}"><a:spcBef><a:spcPts val="1000"/></a:spcBef>{b}'
            f'<a:defRPr sz="{size * 100}"{extra}><a:solidFill><a:schemeClr val="tx1"/></a:solidFill><a:latin typeface="+mn-lt"/></a:defRPr></a:lvl{n}pPr>')


master = f'''{HDR}<p:sldMaster {NS}><p:cSld><p:bg><p:bgRef idx="1002"><a:schemeClr val="accent1"/></p:bgRef></p:bg><p:spTree>
<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>
{sp("Title Placeholder", 48, 30, 864, 80, ph='<p:ph type="title"/>', text=para(run("Master title")), body='anchor="b"')}
{sp("Body Placeholder", 48, 130, 864, 360, ph='<p:ph type="body" idx="1"/>', text=para(run("Master text")))}
{sp("Slide Number", 800, 500, 112, 28, ph='<p:ph type="sldNum" sz="quarter" idx="12"/>', text=para('<a:fld id="{1}" type="slidenum"><a:t>‹#›</a:t></a:fld>', 'algn="r"'))}
{sp("Brand bar", 0, 524, 960, 16, fill=scheme("accent1"))}
</p:spTree></p:cSld>
<p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
<p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
<p:txStyles><p:titleStyle><a:lvl1pPr algn="l"><a:lnSpc><a:spcPct val="90000"/></a:lnSpc><a:buNone/><a:defRPr sz="4000"><a:solidFill><a:schemeClr val="tx2"/></a:solidFill><a:latin typeface="+mj-lt"/></a:defRPr></a:lvl1pPr></p:titleStyle>
<p:bodyStyle>{lvl(1, 26, 18)}{lvl(2, 22, 54)}{lvl(3, 20, 90)}</p:bodyStyle>
<p:otherStyle><a:lvl1pPr><a:defRPr sz="1800"><a:solidFill><a:schemeClr val="tx1"/></a:solidFill><a:latin typeface="+mn-lt"/></a:defRPr></a:lvl1pPr></p:otherStyle></p:txStyles>
</p:sldMaster>'''

layout = f'''{HDR}<p:sldLayout {NS} type="obj"><p:cSld name="Title and Content"><p:spTree>
<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>
{sp("Title 1", 0, 0, 0, 0, geom="", ph='<p:ph type="title"/>', text=para(run("Layout title")))}
{sp("Content 2", 0, 0, 0, 0, geom="", ph='<p:ph idx="1"/>', text=para(run("Layout text")))}
{sp("Number 3", 0, 0, 0, 0, geom="", ph='<p:ph type="sldNum" sz="quarter" idx="12"/>', text=para(run("#")))}
</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>'''

# ---------------------------------------------------------------- slides

s1 = slide(
    sp("Title", 0, 0, 0, 0, geom="", ph='<p:ph type="ctrTitle"/>', text=para(run("Fast Doc Viewer"), 'algn="ctr"')) +
    sp("Subtitle", 120, 300, 720, 60, geom="", ph='<p:ph type="subTitle" idx="1"/>',
       text=para(run("Slide renderer test deck — Тест слайдов"), 'algn="ctr" marL="0" indent="0"'))
)

bullets = (para(run("First point at level one")) +
           para(run("Second point, long enough to wrap onto a second line inside the placeholder box")) +
           para(run("Nested point at level two"), 'lvl="1"') +
           para(run("Numbered one"), '<a:pPr marL="342900" indent="-342900"><a:buFont typeface="+mj-lt"/><a:buAutoNum type="arabicPeriod"/></a:pPr>') +
           para(run("Numbered two"), '<a:pPr marL="342900" indent="-342900"><a:buFont typeface="+mj-lt"/><a:buAutoNum type="arabicPeriod"/></a:pPr>') +
           para(run("Letter a"), '<a:pPr lvl="1" marL="742950" indent="-285750"><a:buAutoNum type="alphaLcParenR"/></a:pPr>') +
           para(run("Letter b"), '<a:pPr lvl="1" marL="742950" indent="-285750"><a:buAutoNum type="alphaLcParenR"/></a:pPr>') +
           para(run("Numbered three"), '<a:pPr marL="342900" indent="-342900"><a:buFont typeface="+mj-lt"/><a:buAutoNum type="arabicPeriod"/></a:pPr>') +
           para(run("Wingdings arrow bullet"), '<a:pPr><a:buFont typeface="Wingdings"/><a:buChar char="Ø"/></a:pPr>') +
           para(run("Bold ", 'b="1"') + run("italic ", 'i="1"') + run("red", '') .replace('<a:rPr lang="en-US" />', f'<a:rPr lang="en-US">{solid("C00000")}</a:rPr>') + run(" and x") + run("2", 'baseline="30000"')))
s2 = slide(
    sp("Title", 0, 0, 0, 0, geom="", ph='<p:ph type="title"/>', text=para(run("Bullets and numbering"))) +
    sp("Content", 0, 0, 0, 0, geom="", ph='<p:ph idx="1"/>', text=bullets) +
    sp("Number", 0, 0, 0, 0, geom="", ph='<p:ph type="sldNum" sz="quarter" idx="12"/>',
       text=para('<a:fld id="{2}" type="slidenum"><a:rPr lang="en-US"/><a:t>‹#›</a:t></a:fld>', 'algn="r"'))
)

grad = ('<a:gradFill><a:gsLst><a:gs pos="0"><a:srgbClr val="FFC000"/></a:gs><a:gs pos="100000"><a:srgbClr val="C00000"/></a:gs></a:gsLst>'
        '<a:lin ang="0" scaled="0"/></a:gradFill>')
white = f'{solid("FFFFFF")}'
label = lambda t: para(run(t, f'sz="1400" b="1"').replace('/>', f'>{solid("FFFFFF")}</a:rPr>', 1), 'algn="ctr"')
style = ('<p:style><a:lnRef idx="2"><a:schemeClr val="accent1"><a:shade val="50000"/></a:schemeClr></a:lnRef>'
         '<a:fillRef idx="1"><a:schemeClr val="accent1"/></a:fillRef><a:effectRef idx="0"><a:schemeClr val="accent1"/></a:effectRef>'
         '<a:fontRef idx="minor"><a:schemeClr val="lt1"/></a:fontRef></p:style>')
styled = sp("Styled", 40, 120, 170, 80, geom="roundRect", text=para(run("Theme style"), 'algn="ctr"'), body='anchor="ctr"').replace("</p:spPr>", "</p:spPr>" + style)
group = (f'<p:grpSp><p:nvGrpSpPr><p:cNvPr id="{nid()}" name="Group"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>'
         f'<p:grpSpPr><a:xfrm rot="1800000"><a:off x="{700 * EMU}" y="{110 * EMU}"/><a:ext cx="{200 * EMU}" cy="{100 * EMU}"/>'
         f'<a:chOff x="0" y="0"/><a:chExt cx="{400 * EMU}" cy="{200 * EMU}"/></a:xfrm></p:grpSpPr>'
         + sp("G1", 0, 0, 190, 200, fill=solid("70AD47"), text=label("Group"), body='anchor="ctr"')
         + sp("G2", 210, 0, 190, 200, geom="ellipse", fill=solid("5B9BD5"), text=label("rot 30°"), body='anchor="ctr"')
         + '</p:grpSp>')
cust = (f'<p:sp><p:nvSpPr><p:cNvPr id="{nid()}" name="Freeform"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr>{xfrm(40, 380, 150, 120)}'
        '<a:custGeom><a:avLst/><a:gdLst/><a:rect l="0" t="0" r="r" b="b"/><a:pathLst><a:path w="100" h="100">'
        '<a:moveTo><a:pt x="0" y="100"/></a:moveTo><a:cubicBezTo><a:pt x="20" y="0"/><a:pt x="80" y="0"/><a:pt x="100" y="100"/></a:cubicBezTo>'
        f'<a:close/></a:path></a:pathLst></a:custGeom>{solid("7030A0")}</p:spPr></p:sp>')
pic = (f'<p:pic><p:nvPicPr><p:cNvPr id="{nid()}" name="Picture"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr>'
       '<p:blipFill><a:blip r:embed="rIdImg"/><a:srcRect l="25000" r="25000"/><a:stretch><a:fillRect/></a:stretch></p:blipFill>'
       f'<p:spPr>{xfrm(560, 380, 100, 120)}<a:prstGeom prst="ellipse"><a:avLst/></a:prstGeom></p:spPr></p:pic>')
s3 = slide(
    sp("Heading", 40, 20, 880, 60, geom="", text=para(run("Shapes, lines and pictures", 'sz="3200" b="1"')), body='anchor="ctr"') +
    styled +
    sp("Ellipse", 240, 120, 120, 80, geom="ellipse", fill=grad, line=ln(2, solid("7F0000")), text=label("Gradient"), body='anchor="ctr"') +
    sp("Chevron", 390, 120, 130, 80, geom="chevron", fill=scheme("accent2"), text=label("Step"), body='anchor="ctr"') +
    sp("Arrow", 550, 130, 120, 60, geom="rightArrow", fill=scheme("accent6", '<a:lumMod val="75000"/>')) +
    sp("Star", 60, 240, 100, 100, geom="star5", fill=solid("FFC000"), line=ln(1, solid("7F6000"))) +
    sp("Callout", 190, 240, 180, 80, geom="wedgeRoundRectCallout", fill=solid("DEEAF6"), line=ln(1.5, solid("2E74B5"), '<a:prstDash val="dash"/>'),
       text=para(run("A callout with dashed outline", 'sz="1400"'), 'algn="ctr"'), body='anchor="ctr"') +
    f'<p:cxnSp><p:nvCxnSpPr><p:cNvPr id="{nid()}" name="Connector"/><p:cNvCxnSpPr/><p:nvPr/></p:nvCxnSpPr><p:spPr>{xfrm(400, 260, 150, 60)}'
    f'<a:prstGeom prst="straightConnector1"><a:avLst/></a:prstGeom>{ln(2.25, solid("404040"), "<a:tailEnd type=\"triangle\"/>")}</p:spPr></p:cxnSp>' +
    group + cust +
    sp("Vertical", 230, 360, 60, 150, fill=solid("F2F2F2"), text=para(run("Vertical", 'sz="1600"'), 'algn="ctr"'), body='vert="vert270" anchor="ctr"') +
    sp("Note", 320, 380, 220, 120, fill=solid("FFF2CC"), line=ln(0.75, solid("BF9000")),
       text=para(run("Autofit text that would overflow this small box and must shrink to fit inside it without spilling", 'sz="2400"')),
       body='anchor="t"').replace('<a:bodyPr anchor="t"/>', '<a:bodyPr anchor="t"><a:normAutofit/></a:bodyPr>') +
    pic
)

s4 = slide(sp("Secret", 100, 100, 600, 100, text=para(run("HIDDEN SLIDE — must not show"))), extra_root=' show="0"')

def tc(text, extra="", tcpr=""):
    return f'<a:tc{extra}><a:txBody><a:bodyPr/><a:lstStyle/>{para(run(text, "sz=\"1600\"") if text else "<a:endParaRPr lang=\"en-US\"/>")}</a:txBody><a:tcPr{tcpr}/></a:tc>'

rows = [
    f'<a:tr h="{36 * EMU}">' + tc("Merged header over three columns", ' gridSpan="3"') + tc("", ' hMerge="1"') + tc("", ' hMerge="1"') + '</a:tr>',
    f'<a:tr h="{30 * EMU}">' + tc("Region") + tc("Q1") + tc("Q2") + '</a:tr>',
    f'<a:tr h="{30 * EMU}">' + tc("North") + tc("1 200") + tc("1 350") + '</a:tr>',
    f'<a:tr h="{30 * EMU}">' + tc("South") + tc("640") + tc("700") + '</a:tr>',
    f'<a:tr h="{30 * EMU}">' + tc("West") + tc("880") + tc("910") + '</a:tr>',
]
table = (f'<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="{nid()}" name="Table"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr>'
         f'<p:xfrm><a:off x="{40 * EMU}" y="{110 * EMU}"/><a:ext cx="{480 * EMU}" cy="{156 * EMU}"/></p:xfrm>'
         '<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table"><a:tbl>'
         '<a:tblPr firstRow="1" bandRow="1"><a:tableStyleId>{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}</a:tableStyleId></a:tblPr>'
         f'<a:tblGrid><a:gridCol w="{200 * EMU}"/><a:gridCol w="{140 * EMU}"/><a:gridCol w="{140 * EMU}"/></a:tblGrid>{"".join(rows)}</a:tbl></a:graphicData></a:graphic></p:graphicFrame>')
chart = (f'<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="{nid()}" name="Chart"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr>'
         f'<p:xfrm><a:off x="{560 * EMU}" y="{110 * EMU}"/><a:ext cx="{360 * EMU}" cy="{260 * EMU}"/></p:xfrm>'
         '<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/chart"><c:chart xmlns:c="http://schemas.openxmlformats.org/drawingml/2006/chart" r:id="rIdChart"/></a:graphicData></a:graphic></p:graphicFrame>')
s5 = slide(
    sp("Title", 0, 0, 0, 0, geom="", ph='<p:ph type="title"/>', text=para(run("Table and chart"))) + table + chart,
    bg=f'<p:bg><p:bgPr>{solid("F7F9FC")}<a:effectLst/></p:bgPr></p:bg>'
)

slides = [s1, s2, s3, s4, s5]

pres = (f'{HDR}<p:presentation {NS}><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rIdM"/></p:sldMasterIdLst><p:sldIdLst>'
        + "".join(f'<p:sldId id="{256 + i}" r:id="rIdS{i + 1}"/>' for i in range(len(slides)))
        + '</p:sldIdLst><p:sldSz cx="12192000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/>'
        '<p:defaultTextStyle><a:lvl1pPr><a:defRPr sz="1800"><a:solidFill><a:schemeClr val="tx1"/></a:solidFill><a:latin typeface="+mn-lt"/></a:defRPr></a:lvl1pPr></p:defaultTextStyle>'
        '</p:presentation>')

ct = (f'{HDR}<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">'
      '<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>'
      '<Default Extension="png" ContentType="image/png"/>'
      '<Override PartName="/ppt/presentation.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"/>'
      + "".join(f'<Override PartName="/ppt/slides/slide{i + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>' for i in range(len(slides)))
      + '<Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/>'
      '<Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/>'
      '<Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/></Types>')

with zipfile.ZipFile(os.path.join(out, "features.pptx"), "w", zipfile.ZIP_DEFLATED) as z:
    z.writestr("[Content_Types].xml", ct)
    z.writestr("_rels/.rels", rels([("rId1", "officeDocument", "ppt/presentation.xml")]))
    z.writestr("ppt/presentation.xml", pres)
    z.writestr("ppt/_rels/presentation.xml.rels", rels([("rIdM", "slideMaster", "slideMasters/slideMaster1.xml"),
                                                       ("rIdT", "theme", "theme/theme1.xml")] +
                                                      [(f"rIdS{i + 1}", "slide", f"slides/slide{i + 1}.xml") for i in range(len(slides))]))
    z.writestr("ppt/theme/theme1.xml", theme)
    z.writestr("ppt/slideMasters/slideMaster1.xml", master)
    z.writestr("ppt/slideMasters/_rels/slideMaster1.xml.rels", rels([("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml"),
                                                                    ("rId2", "theme", "../theme/theme1.xml")]))
    z.writestr("ppt/slideLayouts/slideLayout1.xml", layout)
    z.writestr("ppt/slideLayouts/_rels/slideLayout1.xml.rels", rels([("rId1", "slideMaster", "../slideMasters/slideMaster1.xml")]))
    z.writestr("ppt/media/image1.png", png(240, 160))
    for i, s in enumerate(slides):
        z.writestr(f"ppt/slides/slide{i + 1}.xml", s)
        extra = [("rIdImg", "image", "../media/image1.png")] if i == 2 else []
        z.writestr(f"ppt/slides/_rels/slide{i + 1}.xml.rels", rels([("rId1", "slideLayout", "../slideLayouts/slideLayout1.xml")] + extra))
print("wrote", os.path.join(out, "features.pptx"))
