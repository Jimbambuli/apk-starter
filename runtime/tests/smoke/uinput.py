#!/usr/bin/python3
"""Test game controllers via /dev/uinput (input.sh). Visible system-wide, so: clearly named, alive only while the test runs
(at most LIFETIME seconds, then destroyed even without "quit").
usage: uinput.py OUTFILE NAME:VENDOR:PRODUCT...   writes "<index> /dev/input/eventN" per device to OUTFILE, then reads stdin:
  <index> key CODE VALUE          EV_KEY + SYN_REPORT
  <index> abs CODE VALUE [...]    EV_ABS pairs + SYN_REPORT
  quit
Force feedback the devices get (FF_RUMBLE) is printed: "ff <index> strong <n> weak <n> ms <n>", "ff <index> stop".
NAME may be "vibra": a device that only vibrates (FF_RUMBLE, no keys), as a phone's; "motion": a controller's motion
sensor node (INPUT_PROP_ACCELEROMETER, ABS X Y Z -32768..32767).
Each device: an Xbox-360-like layout (buttons A B X Y TL TR SELECT START MODE THUMBL THUMBR, sticks X Y RX RY
-32768..32767 fuzz 16 flat 128, triggers Z RZ 0..255, hat HAT0X HAT0Y -1..1) on BUS_USB."""
import fcntl, os, select, struct, sys, time

LIFETIME = 60
UI_SET_EVBIT, UI_SET_KEYBIT, UI_SET_ABSBIT, UI_SET_PROPBIT, INPUT_PROP_ACCELEROMETER = 0x40045564, 0x40045565, 0x40045567, 0x4004556E, 6
UI_DEV_SETUP, UI_ABS_SETUP, UI_DEV_CREATE, UI_DEV_DESTROY = 0x405C5503, 0x401C5504, 0x5501, 0x5502
UI_GET_SYSNAME = lambda n: 0x80000000 | (n << 16) | (0x55 << 8) | 44
UI_SET_FFBIT, UI_BEGIN_FF_UPLOAD, UI_END_FF_UPLOAD, UI_BEGIN_FF_ERASE, UI_END_FF_ERASE = 0x4004556B, 0xC06855C8, 0x406855C9, 0xC00C55CA, 0x400C55CB
EV_SYN, EV_KEY, EV_ABS, EV_FF, EV_UINPUT, BUS_USB, FF_RUMBLE = 0, 1, 3, 0x15, 0x101, 3, 0x50
KEYS = [304, 305, 307, 308, 310, 311, 314, 315, 316, 317, 318]
ABS = {0: (-32768, 32767, 16, 128), 1: (-32768, 32767, 16, 128), 3: (-32768, 32767, 16, 128), 4: (-32768, 32767, 16, 128),
       2: (0, 255, 0, 0), 5: (0, 255, 0, 0), 0x10: (-1, 1, 0, 0), 0x11: (-1, 1, 0, 0)}


def create(name, vendor, product):
    fd = os.open("/dev/uinput", os.O_RDWR | os.O_NONBLOCK)
    vibra, motion = "vibra" in name, "motion" in name
    if motion:
        fcntl.ioctl(fd, UI_SET_EVBIT, EV_ABS)
        fcntl.ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_ACCELEROMETER)
        for code in (0, 1, 2):
            fcntl.ioctl(fd, UI_SET_ABSBIT, code)
            fcntl.ioctl(fd, UI_ABS_SETUP, struct.pack("HHiiiiii", code, 0, 0, -32768, 32767, 0, 0, 4096))   # resolution: 4096 per g
    for t in () if motion else (EV_FF,) if vibra else (EV_KEY, EV_ABS, EV_FF):
        fcntl.ioctl(fd, UI_SET_EVBIT, t)
    if not motion: fcntl.ioctl(fd, UI_SET_FFBIT, FF_RUMBLE)
    for k in () if vibra or motion else KEYS:
        fcntl.ioctl(fd, UI_SET_KEYBIT, k)
    for code, (lo, hi, fuzz, flat) in {}.items() if vibra or motion else ABS.items():
        fcntl.ioctl(fd, UI_SET_ABSBIT, code)
        fcntl.ioctl(fd, UI_ABS_SETUP, struct.pack("HHiiiiii", code, 0, 0, lo, hi, fuzz, flat, 0))
    fcntl.ioctl(fd, UI_DEV_SETUP, struct.pack("HHHH80sI", BUS_USB, vendor, product, 0x110, name.encode(), 16))
    fcntl.ioctl(fd, UI_DEV_CREATE)
    sysname = fcntl.ioctl(fd, UI_GET_SYSNAME(64), bytes(64)).split(b"\0")[0].decode()
    sysdir = "/sys/devices/virtual/input/" + sysname
    for _ in range(100):   # the event node and its group permissions (udev)
        ev = [e for e in os.listdir(sysdir) if e.startswith("event")] if os.path.isdir(sysdir) else []
        if ev and os.access("/dev/input/" + ev[0], os.R_OK):
            return fd, "/dev/input/" + ev[0]
        time.sleep(0.05)
    raise SystemExit("uinput: no event node for " + sysname)


effects = {}   # (fd, effect id) -> (strong, weak, ms)
def feedback(i, fd):
    """The kernel's requests on the uinput fd: effects uploaded (kept), erased, played."""
    try:
        data = os.read(fd, 24 * 16)
    except BlockingIOError:
        return
    for o in range(0, len(data), 24):
        ty, code, val = struct.unpack_from("HHi", data, o + 16)
        if ty == EV_UINPUT and code == 1:     # UI_FF_UPLOAD: request id, retval, the effect (type, id, direction, trigger 2, length, delay; union at 16), the old one
            b = bytearray(104); struct.pack_into("I", b, 0, val)
            fcntl.ioctl(fd, UI_BEGIN_FF_UPLOAD, b)
            eid, = struct.unpack_from("h", b, 8 + 2); ms, = struct.unpack_from("H", b, 8 + 10)
            effects[fd, eid] = struct.unpack_from("HH", b, 8 + 16) + (ms,)
            struct.pack_into("i", b, 4, 0)
            fcntl.ioctl(fd, UI_END_FF_UPLOAD, b)
        elif ty == EV_UINPUT and code == 2:   # UI_FF_ERASE
            b = bytearray(12); struct.pack_into("I", b, 0, val)
            fcntl.ioctl(fd, UI_BEGIN_FF_ERASE, b)
            struct.pack_into("i", b, 4, 0)
            fcntl.ioctl(fd, UI_END_FF_ERASE, b)
        elif ty == EV_FF and code < 0x60:
            print("ff %d strong %d weak %d ms %d" % ((i,) + effects[fd, code]) if val else "ff %d stop" % i, flush=True)


def emit(fd, events):
    t = time.time()
    data = b"".join(struct.pack("qqHHi", int(t), int(t % 1 * 1e6), ty, code, val) for ty, code, val in events + [(EV_SYN, 0, 0)])
    os.write(fd, data)


def main():
    out, devs, t0 = sys.argv[1], [], time.time()
    try:
        for spec in sys.argv[2:]:
            name, vendor, product = spec.rsplit(":", 2)
            devs.append(create(name, int(vendor, 16), int(product, 16)))
        with open(out, "w") as f:
            for i, (_, node) in enumerate(devs):
                f.write("%d %s\n" % (i, node))
        end = time.time() + LIFETIME
        while time.time() < end:
            r, _, _ = select.select([sys.stdin] + [d for d, _ in devs], [], [], end - time.time())
            for i, (d, _) in enumerate(devs):
                if d in r:
                    feedback(i, d)
            if not r:
                break
            if sys.stdin not in r:
                continue
            line = sys.stdin.readline()
            if not line or line.strip() == "quit":
                break
            f = line.split()
            fd = devs[int(f[0])][0]
            v = [int(x) for x in f[2:]]
            ty = EV_KEY if f[1] == "key" else EV_ABS
            emit(fd, [(ty, v[i], v[i + 1]) for i in range(0, len(v), 2)])
    finally:
        for fd, _ in devs:
            fcntl.ioctl(fd, UI_DEV_DESTROY)
            os.close(fd)
        print("uinput: %d devices destroyed after %.1f s" % (len(devs), time.time() - t0), flush=True)


main()
