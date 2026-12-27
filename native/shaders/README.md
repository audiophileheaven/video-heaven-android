# Shaders behind Clarity

The originals, copied unchanged: **ArtCNN C4F16 DS** (Artoriuz, commit 0837e53, MIT) and **Anime4K Restore CNN M** (bloc97, commit 7684e95, MIT).
Nothing here is GPL; FSRCNNX is, and stays out. `tools/clarity.py` makes the two files the app carries (`android/app/src/main/assets/clarity/`); never edit those by hand.

What `tools/clarity.py` changes, and why:
- **The finished colour picture instead of the brightness plane.** A picture from the phone's own decoder reaches mpv as RGB; there is no brightness plane, and the original files would never run.
- **OpenGL ES:** no silent mixing of whole and other numbers, `const` only for constants, no reading beyond the picture's edge.
- **Half precision** where the network was made for it: the phone's graphics chip then does about twice as much at once.
- **The strength** (half and half with the plain picture) is part of the last pass instead of two passes more.

mpv itself needed a change for them, too: `native/patches/mpv-03-es-compute.patch`. Try a shader on this PC, without a window, on OpenGL ES (`native/host-test.sh` first, a script of our own that is not in the public copy; mpv must be ours with the patch, `native/work/host/mpv-build`):

    AHV_PASSES=1 AHV_OPTIONS="deband=yes;glsl-shaders=/path/detail.glsl" LD_LIBRARY_PATH=native/work/host/mpv-build native/work/host/paint FILM SECONDS OUT.ppm 1920 1080

It prints what each step cost this PC's graphics card. That says nothing about a phone.
