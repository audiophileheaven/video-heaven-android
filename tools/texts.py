#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""The app's texts: Android's own text files (android/app/src/main/res/values*/strings.xml), one for each language. English is the source; above each text
stands a note for whoever translates it. The app is built without this program: it only helps to write and check them.

  tools/texts.py areas                     the parts the texts fall into, and how many each has
  tools/texts.py sheet [AREA ...]          name, note and English of these parts
  tools/texts.py try LANG FILE ...         looks through translations written as lines "name<TAB>text" (plural forms: a tab between each) and changes nothing
  tools/texts.py put LANG FILE ...         the same, and writes them into the language's file; what is there and not named stays
  tools/texts.py read LANG [AREA ...]      a language's texts as such lines
  tools/texts.py check                     every language: what is missing, unknown or breaks a rule
  tools/texts.py loud LANG                 the texts in which a wrong word could make somebody turn the sound up, as such lines
  tools/texts.py longer                    the made-up language en-XA for test builds: every text 40 % longer, with accents, in brackets

In these lines a place looks as in the file (%1$s, %2$d), a percent sign is one %, a line break is \\n."""
import os, re, sys
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RES = ROOT + "/android/app/src/main/res"
DIRS = {"en": "values", "de": "values-de", "fr": "values-fr", "es": "values-es", "it": "values-it", "pt-BR": "values-pt-rBR", "ro": "values-ro",
        "ja": "values-ja", "ko": "values-ko", "zh-Hans": "values-b+zh+Hans", "zh-Hant": "values-b+zh+Hant"}
# The plural forms of each language, in the order they are written in a line (Android's names; the rest of the forms some of them have are for numbers we never say).
FORMS = {"en": ["one", "other"], "de": ["one", "other"], "fr": ["one", "other"], "es": ["one", "other"], "it": ["one", "other"], "pt-BR": ["one", "other"],
         "ro": ["one", "few", "other"], "ja": ["other"], "ko": ["other"], "zh-Hans": ["other"], "zh-Hant": ["other"], "en-XA": ["one", "other"]}
PLACE = re.compile(r"%(\d)\$([sd])")
STAYS = ["Audiophile Heaven", "Video Heaven", "GNU General Public License", "GNU Lesser General Public License", "MIT License", "Dolby Vision", "Dolby Laboratories", "mpv", "FFmpeg", "libplacebo",
         "FriBidi", "libass", "dav1d", "FreeType", "HarfBuzz", "Fontconfig", "libunibreak", "libxml2", "HDR", "SRT", "ASS", "WebVTT", "OpenGL ES 3.1", "Futatabi", "Steinar H. Gunderson", "DAC"]


def path(lang): return f"{RES}/{DIRS[lang]}/strings.xml"


def undo(s):
    s = s.strip()
    s = re.sub(r"\s*\n\s*", " ", s)
    for a, b in (("&lt;", "<"), ("&gt;", ">"), ("&amp;", "&")): s = s.replace(a, b)
    s = re.sub(r"\\(['\"@?])", r"\1", s)
    return s.replace("%%", "%")


def xml(s):
    s = re.sub(r"%(?!\d\$[sd])", "%%", s)
    for a, b in (("&", "&amp;"), ("<", "&lt;"), (">", "&gt;"), ("'", "\\'"), ('"', '\\"')): s = s.replace(a, b)
    return "\\" + s if s[:1] in "@?" else s


class Text:
    def __init__(self, name, note, area): self.name, self.note, self.area, self.forms, self.free = name, note, area, {}, False
    @property
    def many(self): return "" not in self.forms
    def line(self): return "\t".join(self.forms.values())


def load(file):
    """(areas: name -> title, texts: name -> Text), in the file's order."""
    areas, texts, area, note = {}, {}, "", ""
    if not os.path.exists(file): return areas, texts
    for m in re.finditer(r"<!--(.*?)-->|<string name=\"(\w+)\"([^>]*)>(.*?)</string>|<plurals name=\"(\w+)\">(.*?)</plurals>", open(file, encoding="utf-8").read(), re.S):
        c, one, extra, text, many, items = m.groups()
        if c is not None:
            c = re.sub(r"\s*\n\s*", " ", c).strip()
            h = re.match(r"=+ (\w+): (.*?) =+$", c)
            if h: area = h[1]; areas[area] = h[2]; note = ""
            else: note = c
            continue
        t = Text(one or many, note, area); note = ""
        if one: t.forms[""] = undo(text); t.free = "translatable" in extra
        else: t.forms.update((q, undo(x)) for q, x in re.findall(r"<item quantity=\"(\w+)\">(.*?)</item>", items, re.S))
        texts[t.name] = t
    return areas, texts


def write(file, areas, texts, notes, head):
    out = ['<?xml version="1.0" encoding="utf-8"?>', "<!-- SPDX-License-Identifier: GPL-3.0-or-later -->", f"<!-- {head} -->", "<resources>"]
    at = None
    for t in texts:
        if t.area != at: at = t.area; out += ["", f"    <!-- ==== {at}: {areas.get(at, '')} ==== -->"] if notes else ["", f"    <!-- ==== {at}: ==== -->".replace(": ====", " ====")]
        if notes and t.note: out.append(f"    <!-- {t.note} -->")
        if t.many: out += [f'    <plurals name="{t.name}">'] + [f'        <item quantity="{q}">{xml(x)}</item>' for q, x in t.forms.items()] + ["    </plurals>"]
        else: out.append(f'    <string name="{t.name}"' + (' translatable="false"' if t.free else "") + f">{xml(t.forms[''])}</string>")
    os.makedirs(os.path.dirname(file), exist_ok=True)
    open(file, "w", encoding="utf-8").write("\n".join(out) + "\n</resources>\n")


def english(): return load(path("en"))


def faults(lang, en, forms):
    """What breaks a rule in one translated text."""
    bad = []
    want = ["".join(x) for x in PLACE.findall(next(reversed(en.forms.values())))]
    if en.many and len(forms) != len(FORMS[lang]): return [f"{len(forms)} forms, {lang} has {len(FORMS[lang])}: {', '.join(FORMS[lang])}"]
    if not en.many and len(forms) != 1: return [f"{len(forms)} texts where there is one"]
    for f in forms:
        if not f: bad.append("empty"); continue
        have = ["".join(x) for x in PLACE.findall(f)]
        if sorted(have) != sorted(want): bad.append(f"places {sorted(have)}, English has {sorted(want)}")
        if f != f.strip() or "  " in f: bad.append("spaces at an end or two in a row")
        if "..." in f: bad.append("three dots: … is one character")
        if "%%" in f: bad.append("%% : one % is written here, the file gets its second by itself")
        if f.count("\\n") != en.line().split("\t")[-1].count("\\n"): bad.append("another number of line breaks")
        for w in STAYS:
            if w in en.line() and w not in f: bad.append(f"“{w}” stays as it is")
        letters = [c for c in PLACE.sub("", f) if c.isalpha()]
        if len(letters) > 6 and all(c.isupper() for c in letters) and not all(c.isupper() for c in en.line() if c.isalpha()): bad.append("all capitals")
        if lang == "ro" and re.search("[şţŞŢ]", f): bad.append("ş ţ with a cedilla: Romanian has ș ț")
        if lang.startswith("zh") or lang in ("ja", "ko"):
            if re.search("[àâçéèêëîïôûùüÿœæäößáíóúñãõșțăâî]", f, re.I) and not re.search("[àâçéèêëîïôûùüÿœæäößáíóúñãõ]", en.line(), re.I): bad.append("letters of another language")
        if lang == "zh-Hans" and re.search("[這個們來時說對會應檔設動電視聲臺鎖關開]", f): bad.append("traditional letters")
        if lang == "zh-Hant" and re.search("[这们来时说对会应档设动电视声台锁关开]", f.replace("台", "")): bad.append("simplified letters")
    return bad


def lines(files):
    for f in files:
        for n, l in enumerate(open(f, encoding="utf-8").read().split("\n"), 1):
            if l.strip() and not l.startswith("#"): yield f"{os.path.basename(f)}:{n}", l.split("\t")


def take(lang, files):
    _, en = english()
    new, wrong = {}, 0
    for at, (name, *forms) in lines(files):
        if name not in en or en[name].free: print(f"{at}  {name}: no such text"); wrong += 1; continue
        if name in new: print(f"{at}  {name}: twice"); wrong += 1
        for b in faults(lang, en[name], forms): print(f"{at}  {name}: {b}\n      {' | '.join(forms)}\n      {en[name].line()}"); wrong += 1
        new[name] = forms
    return en, new, wrong


def main(a):
    if not a or a[0] in ("-h", "--help"): return print(__doc__)
    what, a = a[0], a[1:]
    areas, en = english()
    if what == "areas":
        for k, v in areas.items(): print(f"{sum(t.area == k and not t.free for t in en.values()):4}  {k}: {v}")
        print(f"{sum(not t.free for t in en.values()):4}  together")
    elif what == "sheet":
        for w in a:
            if w not in areas: return print("no such part:", w)
        at = None
        for t in en.values():
            if t.free or a and t.area not in a: continue
            if t.area != at: at = t.area; print(f"\n==== {at}: {areas[at]} ====")
            print(f"\n{t.name}\n  {t.note}")
            for q, x in t.forms.items(): print("  " + (f"({q}) " if q else "") + "= " + x)
    elif what == "read":
        _, have = load(path(a[0]))
        for t in en.values():
            if not t.free and (len(a) == 1 or t.area in a[1:]) and t.name in have: print(t.name + "\t" + have[t.name].line())
    elif what == "loud":
        _, have = load(path(a[0]))
        for t in en.values():
            if "[loudness]" in t.note and t.name in have: print(t.name + "\t" + have[t.name].line())
    elif what in ("try", "put"):
        lang, files = a[0], a[1:]
        en, new, wrong = take(lang, files)
        if wrong: print(f"{wrong} to mend"); return 1
        print(f"{len(new)} texts, nothing to mend")
        if what == "try": return
        _, have = load(path(lang))
        out = []
        for t in en.values():
            if t.free: continue
            f = new.get(t.name) or (list(have[t.name].forms.values()) if t.name in have else None)
            if not f: continue
            x = Text(t.name, "", t.area); x.forms = dict(zip(FORMS[lang], f)) if t.many else {"": f[0]}
            out.append(x)
        write(path(lang), areas, out, False, "Notes and the English stand in ../values/strings.xml; tools/texts.py helps to write and check this file.")
        print(f"{len(out)} of {sum(not t.free for t in en.values())} in {DIRS[lang]}")
    elif what == "check":
        bad = 0
        for lang in DIRS:
            if lang == "en": continue
            _, have = load(path(lang))
            if not have: print(f"{lang}: none yet"); continue
            for n, t in have.items():
                for b in ["no such text"] if n not in en else faults(lang, en[n], list(t.forms.values())): print(f"{lang}  {n}: {b}"); bad += 1
            missing = [n for n, t in en.items() if not t.free and n not in have]
            bad += len(missing)
            print(f"{lang}: {len(have)} texts" + (f", missing {len(missing)}: {' '.join(missing[:12])}" if missing else ""))
        return 1 if bad else 0
    elif what == "longer":
        letters = dict(zip("aceinosuyzACEINOSUYZ", "åçéîñöšûýžÅÇÉÎÑÖŠÛÝŽ"))
        def made(s):
            plain = PLACE.sub("", s)
            more = -(-len(plain) * 2 // 5)
            s = "".join(p if PLACE.fullmatch(p) else "".join(letters.get(c, c) for c in p) for p in re.split(r"(%\d\$[sd])", s))
            add = (" öñé ţŵö ţĥŕéé ƒöûŕ" * (more // 18 + 1))[:more].rstrip() if " " in plain.strip() else "ö" * more
            return "[" + s + add + "]"
        out = []
        for t in en.values():
            if t.free: continue
            x = Text(t.name, "", t.area); x.forms = {q: made(f) for q, f in t.forms.items()}
            out.append(x)
        f = ROOT + "/android/app/src/debug/res/values-en-rXA/strings.xml"
        write(f, areas, out, False, "Made by tools/texts.py longer: a language nobody speaks, for test builds only.")
        print(f"{len(out)} texts in {f[len(ROOT) + 1:]}")
    else: print(__doc__); return 2


if __name__ == "__main__": sys.exit(main(sys.argv[1:]))
