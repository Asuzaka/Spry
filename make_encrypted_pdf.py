"""Writes a small PDF encrypted with the standard RC4 40-bit handler (revision 2).

Usage: python make_encrypted_pdf.py out.pdf [password]   (default password: test)
Standard library only, for testing the viewer's password prompt.
"""
import hashlib, struct, sys

PAD = bytes.fromhex("28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A")

def rc4(key, data):
    s = list(range(256)); j = 0
    for i in range(256):
        j = (j + s[i] + key[i % len(key)]) % 256; s[i], s[j] = s[j], s[i]
    out = bytearray(); i = j = 0
    for b in data:
        i = (i + 1) % 256; j = (j + s[i]) % 256; s[i], s[j] = s[j], s[i]
        out.append(b ^ s[(s[i] + s[j]) % 256])
    return bytes(out)

def padded(pw): return (pw.encode("latin-1") + PAD)[:32]

out = sys.argv[1]
password = sys.argv[2] if len(sys.argv) > 2 else "test"
P = -44
file_id = hashlib.md5(b"fast-doc-viewer-test").digest()
O = rc4(hashlib.md5(padded(password)).digest()[:5], padded(password))
key = hashlib.md5(padded(password) + O + struct.pack("<i", P) + file_id).digest()[:5]
U = rc4(key, PAD)

def obj_key(num): return hashlib.md5(key + struct.pack("<i", num)[:3] + b"\0\0").digest()[:10]

pages = 3
objs = {}
objs[1] = b"<< /Type /Catalog /Pages 2 0 R >>"
objs[3] = b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
kids = []
for i in range(pages):
    page_num, content_num = 4 + 2 * i, 5 + 2 * i
    text = b"BT /F1 28 Tf 72 700 Td (Secret page %d of %d) Tj ET" % (i + 1, pages)
    data = rc4(obj_key(content_num), text)
    objs[content_num] = b"<< /Length %d >>\nstream\n" % len(data) + data + b"\nendstream"
    objs[page_num] = b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R >> >> /Contents %d 0 R >>" % content_num
    kids.append(b"%d 0 R" % page_num)
objs[2] = b"<< /Type /Pages /Kids [%s] /Count %d >>" % (b" ".join(kids), pages)
enc = max(objs) + 1
objs[enc] = b"<< /Filter /Standard /V 1 /R 2 /O <%s> /U <%s> /P %d >>" % (O.hex().encode(), U.hex().encode(), P)

data = bytearray(b"%PDF-1.4\n")
offsets = {}
for n in sorted(objs):
    offsets[n] = len(data)
    data += b"%d 0 obj\n" % n + objs[n] + b"\nendobj\n"
xref = len(data)
data += b"xref\n0 %d\n0000000000 65535 f \n" % (enc + 1)
for n in range(1, enc + 1):
    data += b"%010d 00000 n \n" % offsets[n]
data += b"trailer\n<< /Size %d /Root 1 0 R /Encrypt %d 0 R /ID [<%s> <%s>] >>\nstartxref\n%d\n%%%%EOF\n" % (
    enc + 1, enc, file_id.hex().encode(), file_id.hex().encode(), xref)
open(out, "wb").write(data)
print("wrote", out)
