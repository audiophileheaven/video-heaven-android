// SPDX-License-Identifier: GPL-3.0-or-later
// One set of shaders for OpenGL 4.5 (the desktop) and OpenGL ES 3.1/3.2 (a
// phone). What differs is named here; the desktop's half is word for word what
// the shaders said before. ES has no two-channel or 16-bit one-channel images,
// reads and writes one image only as r32f/r32ui, has as few as four images to a
// pass, and filters no 32-bit floats: so results are kept in formats it can both
// store and filter, and whatever is only read comes in as a texture (which a
// phone's chip also reads faster).
#ifdef GL_ES
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp sampler2DArray;
precision highp usampler2DArray;
precision highp image2D;
precision highp image2DArray;
precision highp uimage2D;
precision highp uimage2DArray;
#define FMT_FLOW rgba16f   // a flow, pixels: filtered
#define FMT_FILL rgba16f   // the filled flow at t and its weight: filtered
#define FMT_PATCH rgba32f  // a patch's flow, 0..1 units, and its mean difference
#define FMT_VR2 rgba32f    // the refinement's own two-channel results
#define FMT_UNIT rgba8     // one value 0..1 (visibility, the guard per tile): filtered
#define FMT_STILL rgba8
// what a pass only reads: an image on the desktop (unit img), a texture here (unit tex)
#define READS(fmt, img, tex, name) layout(binding = tex) uniform sampler2DArray name
#define LOAD(name, p) texelFetch(name, p, 0)
#define SIZE(name) textureSize(name, 0)
// what the desktop changes in place: here read from one texture and written to
// another (a chip that keeps its textures compressed may not see, or may spoil,
// what the same dispatch writes)
#define INPLACE(fmt, img, tex, name, name_in) layout(fmt, binding = img) writeonly uniform image2DArray name; layout(binding = tex) uniform sampler2DArray name_in
#define LOAD_IN(name, name_in, p) texelFetch(name_in, p, 0)
#else
#define FMT_FLOW rg32f
#define FMT_FILL rgba32f
#define FMT_PATCH rgba32f
#define FMT_VR2 rg32f
#define FMT_UNIT r16f
#define FMT_STILL rg8
#define READS(fmt, img, tex, name) layout(fmt, binding = img) readonly uniform image2DArray name
#define LOAD(name, p) imageLoad(name, p)
#define SIZE(name) imageSize(name)
#define INPLACE(fmt, img, tex, name, name_in) layout(fmt, binding = img) uniform image2DArray name
#define LOAD_IN(name, name_in, p) imageLoad(name, p)
#endif
