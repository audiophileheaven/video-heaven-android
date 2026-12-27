# heaven-usb

A USB Audio Class driver in Rust for Linux and Android, and what stands right before it: a lock-free ring, a renderer that never allocates or locks, and a
software volume with a gentle start.

- **`uac`**: DACs of class 1, 2 and 3 over the kernel's usbdevfs (no libusb). The clock is set and read back, the packets follow the DAC's own feedback, and
  the samples go out unchanged wherever the DAC takes them.
- **`rt`**: `ring` gives a producer for your samples and the `Renderer` that the driver calls. Fades, the volume, dither once to the DAC's word length.
  An app that has more (effects, other outputs) hangs it in with `rt::App`.
- **`volume`**: 64-bit gain on a spring, exact bypass at 0 dB.
- **`out`**: opens all that for one format and says in plain words what the DAC gets.
- **`uac::sim`** (feature `sim`): a made-up DAC, for tests without one.

```rust
let dac = UsbDac::attach(transport, "my dac", false, &log)?;       // on Android: UsbFs::from_raw_fd(the connection's descriptor)
let shared = RtShared::with_volume(volume.clone());
shared.on_usb.store(true, Relaxed);
let (mut samples, renderer) = ring(48_000, shared.clone(), 2, OutFormat::I32);
let mut out = UsbOut::new(dac);
let opened = out.open(&format, renderer, &log).map_err(|(why, _)| why)?;   // opened.said.verdict
out.start()?;                                                              // now push left-justified i32 samples
```

Set a low level before the first sample: many DACs begin at full scale. GPL-3.0-or-later. The driver follows the design of Flick's (MIT,
github.com/moss-apps/Flick), written anew.
