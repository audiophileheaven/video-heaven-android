#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Stands in for GNU gperf, as far as fontconfig's build needs it (this PC has none): the same C interface (a hash function
and a lookup function over the listed words), with a plain search inside. About a hundred names, looked up while fontconfig
reads its settings: the speed does not matter. Our own code, no GPL.
  gperf.py [-L ANSI-C] [--pic] [-m N] [IN|/dev/stdin] [--output-file OUT]"""
import re, sys

def main():
    args, src, out = sys.argv[1:], None, None
    if "--version" in args: print("GNU gperf 3.1 (stand-in)"); return
    i = 0
    while i < len(args):
        a = args[i]
        if a in ("-L", "-m", "-N", "-H", "-K"): i += 1
        elif a == "--output-file": i += 1; out = args[i]
        elif a.startswith("--output-file="): out = a.split("=", 1)[1]
        elif not a.startswith("-"): src = a
        i += 1
    text = (open(src).read() if src else sys.stdin.read()).replace("\r", "")
    names = {"slot-name": "name", "hash-function-name": "hash", "lookup-function-name": "in_word_set", "string-pool-name": "stringpool"}
    flags, copied, struct = set(), "", ""
    parts = re.split(r"^%%[ \t]*$", text, maxsplit=2, flags=re.M)
    head, words = (parts[0], parts[1]) if len(parts) > 1 else ("", text)
    tail = parts[2] if len(parts) > 2 else ""
    m = re.search(r"^%\{\n(.*?)^%\}\n", head, flags=re.M | re.S)
    if m: copied, head = m.group(1), head[:m.start()] + head[m.end():]
    for line in head.split("\n"):
        d = re.match(r"%define\s+(\S+)\s+(\S+)", line)
        if d: names[d.group(1)] = d.group(2)
        elif line.startswith("%"): flags.add(line[1:].split("=")[0].strip())
        else: struct += line + "\n"
    struct = struct.strip()
    pic = "pic" in flags or "--pic" in args
    kind = re.search(r"(struct\s+\w+)", struct)
    same = "strncasecmp" if "ignore-case" in flags else "strncmp"
    rows = []
    for line in words.split("\n"):
        line = line.strip()
        if not line or line.startswith("#"): continue
        k, _, rest = line.partition(",")
        rows.append((k.strip().strip('"'), rest.strip()))
    o = ["/* ANSI-C code produced by native/tools/gperf.py */", copied.rstrip()]
    if "includes" in flags: o.append("#include <string.h>\n#include <strings.h>")
    else: o.append("#include <stddef.h>\n#include <string.h>")
    H, L, P, S = names["hash-function-name"], names["lookup-function-name"], names["string-pool-name"], names["slot-name"]
    o.append(f"static unsigned int\n{H} (register const char *str, register size_t len)\n{{\n  (void) str;\n  return (unsigned int) len;\n}}\n")
    if not kind:
        # (only the build's own question "which type does the length have": plain words, plain answer)
        o.append(f"const char *\n{L} (register const char *str, register size_t len)\n{{\n  static const char * const words[] = {{{', '.join(chr(34) + k + chr(34) for k, _ in rows) or '0'}}};\n  unsigned int i;")
        o.append(f"  (void) {H} (str, len);\n  for (i = 0; i < sizeof words / sizeof *words; i++)\n    if (words[i] && strlen (words[i]) == len && !strncmp (str, words[i], len)) return words[i];\n  return 0;\n}}")
    else:
        T = kind.group(1)
        o.append(struct + "\n")
        if pic:
            o.append(f"struct {P}_t\n{{")
            o += [f"  char {P}_str{n}[sizeof(\"{k}\")];" for n, (k, _) in enumerate(rows)]
            o.append(f"}};\nstatic const struct {P}_t {P}_contents =\n{{")
            o += [f"  \"{k}\"," for k, _ in rows]
            o.append(f"}};\n#define {P} ((const char *) &{P}_contents)")
        o.append(f"const {T} *\n{L} (register const char *str, register size_t len)\n{{\n  static const {T} wordlist[] =\n    {{")
        for n, (k, rest) in enumerate(rows):
            first = f"(int)(size_t)&((struct {P}_t *)0)->{P}_str{n}" if pic else f'"{k}"'
            o.append(f"      {{{first}{', ' + rest if rest else ''}}},")
        word = f"wordlist[i].{S} + {P}" if pic else f"wordlist[i].{S}"
        o.append(f"    }};\n  unsigned int i;\n  (void) {H} (str, len);\n  for (i = 0; i < sizeof wordlist / sizeof *wordlist; i++)\n    {{\n      register const char *s = {word};\n      if (strlen (s) == len && !{same} (str, s, len)) return &wordlist[i];\n    }}\n  return 0;\n}}")
    o.append(tail)
    r = "\n".join(o) + "\n"
    open(out, "w").write(r) if out else sys.stdout.write(r)

main()
