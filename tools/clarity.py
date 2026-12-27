#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Makes the app's shaders for "Clearer picture" from the originals in native/shaders (MIT):  tools/clarity.py
What is changed and why: native/shaders/README.md."""
import pathlib, re
R = pathlib.Path(__file__).resolve().parent.parent
OUT = R / 'android/app/src/main/assets/clarity'
OUT.mkdir(parents=True, exist_ok=True)

# a cubic (Catmull-Rom) of the picture before, in nine reads: the plain half of the mixture
CUBIC = '''vec3 plain(vec2 pos) {
    vec2 p = pos * MAIN_size, c = floor(p - 0.5) + 0.5, f = p - c;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f)), w1 = 1.0 + f * f * (-2.5 + 1.5 * f), w2 = f * (0.5 + f * (2.0 - 1.5 * f)), w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w = w1 + w2, a = (c - 1.0) * MAIN_pt, b = (c + w2 / w) * MAIN_pt, d = (c + 2.0) * MAIN_pt;
    return MAIN_tex(vec2(a.x, a.y)).rgb * (w0.x * w0.y) + MAIN_tex(vec2(b.x, a.y)).rgb * (w.x * w0.y) + MAIN_tex(vec2(d.x, a.y)).rgb * (w3.x * w0.y)
         + MAIN_tex(vec2(a.x, b.y)).rgb * (w0.x * w.y) + MAIN_tex(vec2(b.x, b.y)).rgb * (w.x * w.y) + MAIN_tex(vec2(d.x, b.y)).rgb * (w3.x * w.y)
         + MAIN_tex(vec2(a.x, d.y)).rgb * (w0.x * w3.y) + MAIN_tex(vec2(b.x, d.y)).rgb * (w.x * w3.y) + MAIN_tex(vec2(d.x, d.y)).rgb * (w3.x * w3.y);
}
'''
LIGHT = 'vec3(0.2126, 0.7152, 0.0722)'


def split(text):
    """The words before the first pass, and the passes."""
    at = [m.start() for m in re.finditer(r'^//!DESC', text, re.M)]
    return text[:at[0]], [text[a:b] for a, b in zip(at, at[1:] + [len(text)])]


def once(s, a, b, n=1):
    assert s.count(a) == n, (s.count(a), a)
    return s.replace(a, b)


def detail():
    licence, passes = split((R / 'native/shaders/artcnn/ArtCNN_C4F16_DS.glsl').read_text())
    out = [licence.rstrip(), '', '// Changed for Audiophile Heaven Video Player by tools/clarity.py: see native/shaders/README.md there.', '']
    for p in passes[:-1]:
        p = p.replace('LUMA', 'MAIN')
        head, body = p.split('#extension', 1)
        body = body.split('#endif', 1)[1]
        body = body.replace('f16', '')
        # (half precision for everything the network counts with; places in the picture are whole numbers and stay exact)
        body = '#define V4 vec4\n#define M4 mat4\n#define F float\nprecision mediump float;\n' + body.lstrip('\n')
        body = once(body, 'const uvec2 local_xy = gl_LocalInvocationID.xy;', 'ivec2 local_xy = ivec2(gl_LocalInvocationID.xy);')
        body = body.replace('for (uint ', 'for (int ')
        source = re.search(r'texelFetch\((\w+)_raw, input_base', body).group(1)
        m = re.search(r'const ivec2 input_base = \(base \+ ivec2\(x,y\) - offset\) \* ivec2\((\d), \1\);', body)
        body = once(body, m.group(0), f'ivec2 input_base = clamp(base + ivec2(x, y) - offset, ivec2(0), ivec2({source}_size) / {m.group(1)} - 1) * {m.group(1)};')
        body = re.sub(r'^(\s+)const ', r'\1', body, flags=re.M)
        if source == 'MAIN':
            body = once(body, 'F(MAIN_mul * texelFetch(MAIN_raw, input_base + ivec2(0, 0), 0).x)', f'dot((MAIN_mul * texelFetch(MAIN_raw, input_base, 0)).rgb, {LIGHT})')
        out.append(head + body.rstrip() + '\nprecision highp float;\n')
    last = passes[-1].split('#extension')[0].replace('LUMA', 'MAIN')
    last = once(last, '//!COMPUTE 12 16 12 16\n', '')
    last = once(last, '//!BIND conv2d_6\n', '//!BIND MAIN\n//!BIND conv2d_6\n')
    out.append(last + CUBIC + f'''vec4 hook() {{
    vec2 f0 = fract(conv2d_6_pos * conv2d_6_size);
    ivec2 i0 = ivec2(f0 * 2.0);
    float made = conv2d_6_tex((vec2(0.5) - f0) * conv2d_6_pt + conv2d_6_pos)[i0.y * 2 + i0.x];
    vec3 c = plain(MAIN_pos);
    // (the network's brightness, half and half with the plain one; the colours stay the film's)
    return vec4(clamp(c + 0.5 * (clamp(made, 0.0, 1.0) - dot(c, {LIGHT})), 0.0, 1.0), 1.0);
}}
''')
    (OUT / 'detail.glsl').write_text('\n'.join(out))


def drawn():
    text = (R / 'native/shaders/anime4k/Anime4K_Restore_CNN_M.glsl').read_text()
    licence, passes = split(text)
    out = [licence.rstrip(), '', '// Changed for Audiophile Heaven Video Player by tools/clarity.py: see native/shaders/README.md there.', '']
    for p in passes[:-1]:
        head = ''.join(l + '\n' for l in p.splitlines() if l.startswith('//!'))
        body = ''.join(l + '\n' for l in p.splitlines() if not l.startswith('//!'))
        out.append(head + 'precision mediump float;\n' + body.rstrip() + '\nprecision highp float;\n')
    p = passes[-1]
    assert 'return result + MAIN_tex(MAIN_pos);' in p, p[-300:]
    out.append(p.replace('return result + MAIN_tex(MAIN_pos);', 'return 0.5 * result + MAIN_tex(MAIN_pos); // (half its strength)').rstrip() + '\n')
    (OUT / 'drawn.glsl').write_text('\n'.join(out))


detail(); drawn()
for f in sorted(OUT.glob('*.glsl')):
    print(f.relative_to(R), f.stat().st_size, 'bytes,', len(re.findall('^//!DESC', f.read_text(), re.M)), 'passes')
