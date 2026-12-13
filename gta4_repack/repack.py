#!/usr/bin/env python3
"""Reempaqueta el APK oficial de XHYN (v442): mismo código y librerías, con tu arte, tus íconos y tu nombre.

uso: repack.py entrada.apk salida_sin_firmar.apk
"""
import io, os, struct, sys, zipfile
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
APP_ID = "com.grandtheftautoiv.app"
APP_LABEL = "Grand Theft Auto IV"
OLD_ID = "com.xhyn.ivrecomp"
OLD_LABEL = "XHYN IV"

# ---------------------------------------------------------------- AXML (manifiesto)
def patch_manifest(data, replacements):
    t, hs, size = struct.unpack("<HHI", data[:8])
    assert t == 0x0003, "no es un AXML"
    off = 8
    ct, chs, csize, n, sc, flags, sstart, ststart = struct.unpack("<HHIIIIII", data[off:off + 28])
    assert ct == 0x0001 and sc == 0 and not (flags & 0x100), "string pool inesperado (se esperaba UTF-16 sin estilos)"
    offs = struct.unpack("<%dI" % n, data[off + 28: off + 28 + 4 * n])
    base = off + sstart
    strings = []
    for o in offs:
        p = base + o
        l = struct.unpack("<H", data[p:p + 2])[0]
        assert l < 0x8000
        strings.append(data[p + 2:p + 2 + 2 * l].decode("utf-16le"))
    done = []
    for i, s in enumerate(strings):
        if s in replacements:
            strings[i] = replacements[s]; done.append(s)
    missing = [k for k in replacements if k not in done]
    assert not missing, "no encontré en el manifiesto: %s" % missing
    body = bytearray(); new_offs = []
    for s in strings:
        new_offs.append(len(body))
        body += struct.pack("<H", len(s)) + s.encode("utf-16le") + b"\x00\x00"
    while len(body) % 4: body += b"\x00"
    header_size = 28
    new_sstart = header_size + 4 * n
    new_csize = new_sstart + len(body)
    pool = struct.pack("<HHIIIIII", 0x0001, header_size, new_csize, n, 0, flags, new_sstart, 0)
    pool += struct.pack("<%dI" % n, *new_offs) + bytes(body)
    rest = data[off + csize:]
    out = struct.pack("<HHI", 0x0003, hs, 8 + len(pool) + len(rest)) + pool + rest
    return out

def manifest_strings(data):
    off = 8
    _, _, _, n, _, flags, sstart, _ = struct.unpack("<HHIIIIII", data[off:off + 28])
    offs = struct.unpack("<%dI" % n, data[off + 28: off + 28 + 4 * n])
    base = off + sstart; res = []
    for o in offs:
        p = base + o; l = struct.unpack("<H", data[p:p + 2])[0]
        res.append(data[p + 2:p + 2 + 2 * l].decode("utf-16le"))
    return res

# ---------------------------------------------------------------- imágenes
def png_bytes(img):
    b = io.BytesIO(); img.save(b, "PNG", optimize=True); return b.getvalue()

def jpg_bytes(img):
    b = io.BytesIO(); img.convert("RGB").save(b, "JPEG", quality=88, optimize=True); return b.getvalue()

def cover(img, size):
    w, h = size; iw, ih = img.size
    s = max(w / iw, h / ih)
    r = img.resize((max(w, round(iw * s)), max(h, round(ih * s))), Image.LANCZOS)
    x = (r.size[0] - w) // 2; y = int((r.size[1] - h) * 0.25)   # conserva la parte de arriba (la cara)
    return r.crop((x, y, x + w, y + h))

def main(src, dst):
    bg = Image.open(os.path.join(HERE, "bg.jpg")).convert("RGB")
    icons = {f[:-4]: open(os.path.join(HERE, "touch_icons", f), "rb").read()
             for f in os.listdir(os.path.join(HERE, "touch_icons")) if f.endswith(".png")}
    zin = zipfile.ZipFile(src)
    names = zin.namelist()
    patched = {}

    # manifiesto: nombre e ID
    patched["AndroidManifest.xml"] = patch_manifest(zin.read("AndroidManifest.xml"),
                                                     {OLD_ID: APP_ID, OLD_LABEL: APP_LABEL})
    # fondo del launcher: el arte propio en lugar del original; las capas con personaje y logo quedan transparentes
    res = {n: Image.open(io.BytesIO(zin.read(n))) for n in ("res/v3.jpg", "res/ZG.png", "res/uR.png", "res/XU.png", "res/v8.png")}
    patched["res/v3.jpg"] = jpg_bytes(cover(bg, res["res/v3.jpg"].size))
    patched["res/ZG.png"] = png_bytes(cover(bg, res["res/ZG.png"].size).convert("RGB"))
    for n in ("res/uR.png", "res/XU.png", "res/v8.png"):
        patched[n] = png_bytes(Image.new("RGBA", res[n].size, (0, 0, 0, 0)))
    # íconos táctiles
    used = 0
    for name, data in icons.items():
        entry = "assets/Resources/touch-icons/%s.png" % name
        if entry in names:
            patched[entry] = data; used += 1
        else:
            print("  (el APK no tiene", entry, ")")
    print("íconos táctiles reemplazados:", used)

    with zipfile.ZipFile(dst, "w") as zout:
        for zi in zin.infolist():
            if zi.filename.startswith("META-INF/") and zi.filename.endswith((".SF", ".RSA", ".DSA", ".EC", ".MF")):
                continue
            data = patched.get(zi.filename, None)
            if data is None: data = zin.read(zi.filename)
            ni = zipfile.ZipInfo(zi.filename, zi.date_time)
            ni.compress_type = zi.compress_type
            ni.external_attr = zi.external_attr
            ni.create_system = zi.create_system
            zout.writestr(ni, data)
    print("entradas:", len(names), "· parcheadas:", len(patched), "·", dst, os.path.getsize(dst) // 1048576, "MB")

if __name__ == "__main__":
    if len(sys.argv) != 3: raise SystemExit(__doc__)
    main(sys.argv[1], sys.argv[2])
