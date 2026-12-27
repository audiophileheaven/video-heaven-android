#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""The built libraries, checked before the app may use them:  check-so.py native/out/<abi> [FOLDER whose path must not be inside ...]
16 KB pages; nothing needed that Android or we do not have; no text relocations; no path of this PC inside; LGPL words."""
import os, re, struct, sys

ANDROID = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libandroid.so", "libmediandk.so", "libEGL.so", "libGLESv2.so", "libGLESv3.so", "libaaudio.so", "libOpenSLES.so", "libnativewindow.so"}
folder = sys.argv[1]
ours = {f for f in os.listdir(folder) if f.endswith(".so")}
want = {"libavutil.so", "libswresample.so", "libswscale.so", "libavcodec.so", "libavfilter.so", "libavformat.so", "libmpv.so", "libahv.so"}
bad = [f"missing: {f}" for f in sorted(want - ours)]
for f in sorted(ours):
    b = open(os.path.join(folder, f), "rb").read()
    if b[:4] != b"\x7fELF": bad.append(f"{f}: no library"); continue
    wide = b[4] == 2
    if wide: phoff, = struct.unpack_from("<Q", b, 32); size, num = struct.unpack_from("<HH", b, 54)
    else: phoff, = struct.unpack_from("<I", b, 28); size, num = struct.unpack_from("<HH", b, 42)
    loads, dyn, small = [], None, 1 << 60
    for i in range(num):
        p = phoff + i * size
        if wide: t, _, off, va, _, fs, _, al = struct.unpack_from("<IIQQQQQQ", b, p)
        else: t, off, va, _, fs, _, _, al = struct.unpack_from("<IIIIIIII", b, p)
        if t == 1: loads.append((va, off, fs)); small = min(small, al)
        if t == 2: dyn = (off, fs)
    where = lambda v: next((v - va + off for va, off, fs in loads if va <= v < va + fs), None)
    tags, step = [], 16 if wide else 8
    if dyn:
        for o in range(dyn[0], dyn[0] + dyn[1], step):
            tag, val = struct.unpack_from("<qQ" if wide else "<iI", b, o)
            if tag == 0: break
            tags.append((tag, val))
    names = where(dict(tags).get(5, 0)) or 0
    text = lambda o: b[names + o:b.index(b"\0", names + o)].decode()
    needs = [text(v) for t, v in tags if t == 1]
    if small < 16384: bad.append(f"{f}: pages of {small} bytes, wanted 16384")
    for t, v in tags:
        if t in (15, 29): bad.append(f"{f}: looks for libraries in {text(v)!r}")
    if any(t == 22 for t, _ in tags): bad.append(f"{f}: text relocations")
    for n in needs:
        if n not in ANDROID and n not in ours: bad.append(f"{f}: needs {n}")
    home = [h for p in ("/home/", *sys.argv[2:]) for h in re.findall(re.escape(p.encode()) + rb"[\x20-\x7e]{0,80}", b)]
    if home: bad.append(f"{f}: a path of this PC inside: {home[0].decode()}")
    words = [w for w in (b"--enable-gpl", b"--enable-version3", b"--enable-nonfree", b"GPL version 2 or later", b"GPL version 3") if w in b and not (w.startswith(b"GPL") and b"L" + w in b)]
    if f != "libahv.so" and words: bad.append(f"{f}: licence words {[w.decode() for w in words]}")
    print(f"  {f}: {len(b) / 1048576:.1f} MB, pages {small}, needs {' '.join(needs)}")
for x in bad: print("BAD:", x)
sys.exit(1 if bad else 0)
