// SPDX-License-Identifier: GPL-3.0-or-later
//! Linux usbdevfs: the kernel's own user-space USB interface, through the
//! file descriptor Android's `UsbDeviceConnection` opens for us (or a
//! `/dev/bus/usb` node on Linux). Plain ioctls, no libusb.
//!
//! Struct layouts follow `include/uapi/linux/usbdevice_fs.h`; the ioctl
//! numbers are computed from the struct sizes, so they are right on both
//! 64-bit and 32-bit targets.

use std::ffi::c_void;
use std::io;
use std::os::fd::{AsRawFd, BorrowedFd, OwnedFd, RawFd};
use std::sync::Arc;
use std::time::{Duration, Instant};

use super::transport::{Done, IsoPipe, Speed, Transport};

#[repr(C)]
struct CtrlTransfer {
    request_type: u8,
    request: u8,
    value: u16,
    index: u16,
    length: u16,
    timeout: u32,
    data: *mut c_void,
}

#[repr(C)]
struct SetInterface {
    interface: u32,
    altsetting: u32,
}

#[repr(C)]
struct UrbHead {
    kind: u8,
    endpoint: u8,
    status: i32,
    flags: u32,
    buffer: *mut c_void,
    buffer_length: i32,
    actual_length: i32,
    start_frame: i32,
    number_of_packets: i32,
    error_count: i32,
    signr: u32,
    usercontext: *mut c_void,
}

#[repr(C)]
#[derive(Clone, Copy, Default)]
struct IsoDesc {
    length: u32,
    actual_length: u32,
    status: u32,
}

#[repr(C)]
struct UsbIoctl {
    ifno: i32,
    ioctl_code: i32,
    data: *mut c_void,
}

#[repr(C)]
struct DisconnectClaim {
    interface: u32,
    flags: u32,
    driver: [u8; 256],
}

const IOC_NONE: u32 = 0;
const IOC_WRITE: u32 = 1;
const IOC_READ: u32 = 2;

const fn ioc(dir: u32, nr: u32, size: usize) -> u32 {
    (dir << 30) | ((size as u32) << 16) | ((b'U' as u32) << 8) | nr
}

const CONTROL: u32 = ioc(IOC_READ | IOC_WRITE, 0, size_of::<CtrlTransfer>());
const SETINTERFACE: u32 = ioc(IOC_READ, 4, size_of::<SetInterface>());
const SUBMITURB: u32 = ioc(IOC_READ, 10, size_of::<UrbHead>());
const DISCARDURB: u32 = ioc(IOC_NONE, 11, 0);
const REAPURBNDELAY: u32 = ioc(IOC_WRITE, 13, size_of::<*mut c_void>());
const RELEASEINTERFACE: u32 = ioc(IOC_READ, 16, size_of::<u32>());
const IOCTL: u32 = ioc(IOC_READ | IOC_WRITE, 18, size_of::<UsbIoctl>());
const CONNECT: u32 = ioc(IOC_NONE, 23, 0);
const DISCONNECT_CLAIM: u32 = ioc(IOC_READ, 27, size_of::<DisconnectClaim>());
const GET_SPEED: u32 = ioc(IOC_NONE, 31, 0);

const URB_TYPE_ISO: u8 = 0;
const URB_ISO_ASAP: u32 = 0x02;
/// Detach whatever kernel driver holds the interface (usbdevice_fs.h).
const DISCONNECT_CLAIM_EXCEPT_DRIVER: u32 = 0x02;

fn ioctl(fd: RawFd, req: u32, arg: *mut c_void) -> io::Result<i32> {
    // SAFETY: every caller passes an argument of the layout `req` encodes.
    let r = unsafe { libc::ioctl(fd, req as _, arg) };
    if r < 0 { Err(io::Error::last_os_error()) } else { Ok(r) }
}

/// An open usbfs device. Cloning the `Arc` shares the same open file
/// (and its interface claims).
pub struct UsbFs {
    fd: OwnedFd,
}

impl UsbFs {
    /// Use a file descriptor someone else opened (Android). It is
    /// duplicated: the caller may close its own copy.
    pub fn from_raw_fd(fd: RawFd) -> io::Result<UsbFs> {
        if fd < 0 {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "no file descriptor"));
        }
        // SAFETY: the caller guarantees `fd` is open for this call.
        let b = unsafe { BorrowedFd::borrow_raw(fd) };
        Ok(UsbFs { fd: b.try_clone_to_owned()? })
    }

    /// Open a usbfs node directly (Linux, root or udev permission).
    pub fn open(path: &std::path::Path) -> io::Result<UsbFs> {
        use std::os::unix::fs::OpenOptionsExt;
        let f = std::fs::OpenOptions::new().read(true).write(true).custom_flags(libc::O_CLOEXEC).open(path)?;
        Ok(UsbFs { fd: f.into() })
    }

    fn raw(&self) -> RawFd {
        self.fd.as_raw_fd()
    }
}

impl Transport for Arc<UsbFs> {
    fn raw_descriptors(&self) -> io::Result<Vec<u8>> {
        let mut out = Vec::new();
        let mut buf = [0u8; 4096];
        loop {
            // SAFETY: `buf` is valid for its length.
            let n = unsafe { libc::pread(self.raw(), buf.as_mut_ptr() as *mut c_void, buf.len(), out.len() as libc::off_t) };
            if n < 0 {
                return Err(io::Error::last_os_error());
            }
            if n == 0 {
                break;
            }
            out.extend_from_slice(&buf[..n as usize]);
            if out.len() > 1 << 20 {
                break;
            }
        }
        Ok(out)
    }

    fn speed(&self) -> Speed {
        match ioctl(self.raw(), GET_SPEED, std::ptr::null_mut()) {
            Ok(1) => Speed::Low,
            Ok(2) => Speed::Full,
            Ok(3) | Ok(4) => Speed::High,
            Ok(5) | Ok(6) => Speed::Super,
            _ => Speed::Unknown,
        }
    }

    fn control_in(&self, request_type: u8, request: u8, value: u16, index: u16, buf: &mut [u8]) -> io::Result<usize> {
        let mut c = CtrlTransfer {
            request_type: request_type | 0x80,
            request,
            value,
            index,
            length: buf.len().min(u16::MAX as usize) as u16,
            timeout: 1000,
            data: buf.as_mut_ptr() as *mut c_void,
        };
        Ok(ioctl(self.raw(), CONTROL, &mut c as *mut _ as *mut c_void)? as usize)
    }

    fn control_out(&self, request_type: u8, request: u8, value: u16, index: u16, data: &[u8]) -> io::Result<()> {
        let mut copy = data.to_vec();
        let mut c = CtrlTransfer {
            request_type: request_type & 0x7f,
            request,
            value,
            index,
            length: copy.len().min(u16::MAX as usize) as u16,
            timeout: 1000,
            data: if copy.is_empty() { std::ptr::null_mut() } else { copy.as_mut_ptr() as *mut c_void },
        };
        ioctl(self.raw(), CONTROL, &mut c as *mut _ as *mut c_void).map(|_| ())
    }

    fn set_interface(&self, interface: u8, alt: u8) -> io::Result<()> {
        let mut s = SetInterface { interface: interface as u32, altsetting: alt as u32 };
        ioctl(self.raw(), SETINTERFACE, &mut s as *mut _ as *mut c_void).map(|_| ())
    }

    fn claim(&self, interface: u8) -> io::Result<()> {
        let mut d = DisconnectClaim { interface: interface as u32, flags: DISCONNECT_CLAIM_EXCEPT_DRIVER, driver: [0; 256] };
        // "except driver usbfs": detach any kernel driver, then claim.
        d.driver[..5].copy_from_slice(b"usbfs");
        ioctl(self.raw(), DISCONNECT_CLAIM, &mut d as *mut _ as *mut c_void).map(|_| ())
    }

    fn release(&self, interface: u8) -> io::Result<()> {
        let mut n = interface as u32;
        ioctl(self.raw(), RELEASEINTERFACE, &mut n as *mut _ as *mut c_void).map(|_| ())
    }

    fn reconnect(&self, interface: u8) -> io::Result<()> {
        let mut io = UsbIoctl { ifno: interface as i32, ioctl_code: CONNECT as i32, data: std::ptr::null_mut() };
        ioctl(self.raw(), IOCTL, &mut io as *mut _ as *mut c_void).map(|_| ())
    }

    fn iso_pipe(&self, slots: &[(usize, usize)]) -> io::Result<Box<dyn IsoPipe>> {
        let slots = slots
            .iter()
            .map(|&(bytes, packets)| Slot {
                urb: UrbBox::new(packets),
                buf: vec![0u8; bytes.max(1)],
                offsets: vec![0; packets.max(1)],
                in_flight: false,
            })
            .collect();
        Ok(Box::new(UsbFsPipe { dev: self.clone(), slots }))
    }
}

/// A URB header followed by its packet descriptors, 8-byte aligned.
struct UrbBox {
    mem: Vec<u64>,
    packets: usize,
}

impl UrbBox {
    fn new(packets: usize) -> UrbBox {
        let bytes = size_of::<UrbHead>() + packets.max(1) * size_of::<IsoDesc>();
        UrbBox { mem: vec![0u64; bytes.div_ceil(8)], packets: packets.max(1) }
    }
    fn head(&mut self) -> &mut UrbHead {
        // SAFETY: `mem` is large enough and 8-byte aligned for UrbHead.
        unsafe { &mut *(self.mem.as_mut_ptr() as *mut UrbHead) }
    }
    fn descs(&mut self) -> &mut [IsoDesc] {
        // SAFETY: the descriptors follow the header inside `mem`.
        unsafe {
            let p = (self.mem.as_mut_ptr() as *mut u8).add(size_of::<UrbHead>()) as *mut IsoDesc;
            std::slice::from_raw_parts_mut(p, self.packets)
        }
    }
    fn descs_ref(&self) -> &[IsoDesc] {
        // SAFETY: as above, read-only.
        unsafe {
            let p = (self.mem.as_ptr() as *const u8).add(size_of::<UrbHead>()) as *const IsoDesc;
            std::slice::from_raw_parts(p, self.packets)
        }
    }
    fn ptr(&mut self) -> *mut c_void {
        self.mem.as_mut_ptr() as *mut c_void
    }
}

struct Slot {
    urb: UrbBox,
    buf: Vec<u8>,
    offsets: Vec<usize>,
    in_flight: bool,
}

struct UsbFsPipe {
    dev: Arc<UsbFs>,
    slots: Vec<Slot>,
}

// SAFETY: the raw pointers inside the URBs point into buffers this pipe owns;
// the pipe is used from one thread at a time.
unsafe impl Send for UsbFsPipe {}

impl UsbFsPipe {
    fn reap_one(&mut self) -> io::Result<Option<Done>> {
        let mut p: *mut c_void = std::ptr::null_mut();
        match ioctl(self.dev.raw(), REAPURBNDELAY, &mut p as *mut *mut c_void as *mut c_void) {
            Ok(_) => {
                // SAFETY: the kernel hands back a URB pointer we submitted.
                let (slot, status, errs) = unsafe {
                    let h = &*(p as *const UrbHead);
                    (h.usercontext as usize, h.status, h.error_count)
                };
                if let Some(s) = self.slots.get_mut(slot) {
                    s.in_flight = false;
                }
                Ok(Some(Done { slot, status, packet_errors: errs.max(0) as u32 }))
            }
            Err(e) if e.raw_os_error() == Some(libc::EAGAIN) => Ok(None),
            Err(e) => Err(e),
        }
    }
}

impl IsoPipe for UsbFsPipe {
    fn buffer(&mut self, slot: usize) -> &mut [u8] {
        &mut self.slots[slot].buf
    }

    fn submit(&mut self, slot: usize, ep: u8, lens: &[u32]) -> io::Result<()> {
        let fd = self.dev.raw();
        let s = &mut self.slots[slot];
        let n = lens.len().min(s.urb.packets);
        let mut total = 0usize;
        {
            let descs = s.urb.descs();
            for (i, &l) in lens[..n].iter().enumerate() {
                descs[i] = IsoDesc { length: l, actual_length: 0, status: 0 };
                s.offsets[i] = total;
                total += l as usize;
            }
        }
        if total > s.buf.len() {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "packets exceed the slot buffer"));
        }
        let buf = s.buf.as_mut_ptr() as *mut c_void;
        let h = s.urb.head();
        *h = UrbHead {
            kind: URB_TYPE_ISO,
            endpoint: ep,
            status: 0,
            flags: URB_ISO_ASAP,
            buffer: buf,
            buffer_length: total as i32,
            actual_length: 0,
            start_frame: 0,
            number_of_packets: n as i32,
            error_count: 0,
            signr: 0,
            usercontext: slot as *mut c_void,
        };
        ioctl(fd, SUBMITURB, s.urb.ptr())?;
        s.in_flight = true;
        Ok(())
    }

    fn wait(&mut self, timeout_ms: i32) -> io::Result<Option<Done>> {
        if let Some(d) = self.reap_one()? {
            return Ok(Some(d));
        }
        let mut pfd = libc::pollfd { fd: self.dev.raw(), events: libc::POLLOUT, revents: 0 };
        // SAFETY: one valid pollfd.
        let r = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
        if r < 0 {
            let e = io::Error::last_os_error();
            if e.kind() == io::ErrorKind::Interrupted {
                return Ok(None);
            }
            return Err(e);
        }
        if r == 0 {
            return Ok(None);
        }
        if let Some(d) = self.reap_one()? {
            return Ok(Some(d));
        }
        if pfd.revents & (libc::POLLERR | libc::POLLHUP) != 0 {
            return Err(io::Error::from_raw_os_error(libc::ENODEV));
        }
        Ok(None)
    }

    fn packet_actual(&self, slot: usize, i: usize) -> u32 {
        self.slots[slot].urb.descs_ref().get(i).map(|d| d.actual_length).unwrap_or(0)
    }

    fn packet_offset(&self, slot: usize, i: usize) -> usize {
        self.slots[slot].offsets.get(i).copied().unwrap_or(0)
    }

    fn cancel_all(&mut self) {
        let fd = self.dev.raw();
        for s in &mut self.slots {
            if s.in_flight {
                let _ = ioctl(fd, DISCARDURB, s.urb.ptr());
            }
        }
        let deadline = Instant::now() + Duration::from_millis(600);
        while self.in_flight() > 0 && Instant::now() < deadline {
            match self.wait(20) {
                Ok(_) => {}
                Err(_) => {
                    // Device gone: the kernel still completes the URBs; keep reaping.
                    std::thread::sleep(Duration::from_millis(2));
                    let _ = self.reap_one();
                }
            }
        }
    }

    fn in_flight(&self) -> usize {
        self.slots.iter().filter(|s| s.in_flight).count()
    }
}

impl Drop for UsbFsPipe {
    fn drop(&mut self) {
        if self.in_flight() > 0 {
            self.cancel_all();
        }
        if self.in_flight() > 0 {
            // The kernel still owns these URBs: leak their memory rather
            // than let it write into freed buffers.
            for s in std::mem::take(&mut self.slots) {
                if s.in_flight {
                    std::mem::forget(s);
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ioctl_numbers_match_the_kernel_header() {
        // Values from usbdevice_fs.h on 64-bit Linux.
        if size_of::<*mut c_void>() == 8 {
            assert_eq!(CONTROL, 0xc018_5500);
            assert_eq!(SETINTERFACE, 0x8008_5504);
            assert_eq!(SUBMITURB, 0x8038_550a);
            assert_eq!(DISCARDURB, 0x0000_550b);
            assert_eq!(REAPURBNDELAY, 0x4008_550d);
            assert_eq!(RELEASEINTERFACE, 0x8004_5510);
            assert_eq!(IOCTL, 0xc010_5512);
            assert_eq!(CONNECT, 0x0000_5517);
            assert_eq!(DISCONNECT_CLAIM, 0x8108_551b);
            assert_eq!(GET_SPEED, 0x0000_551f);
        }
    }
}
