#!/usr/bin/python3
"""Test game controllers via /dev/uinput (input.sh). Visible system-wide, so: clearly named, alive only while the test runs
(at most LIFETIME seconds, then destroyed even without "quit").
usage: uinput.py OUTFILE NAME:VENDOR:PRODUCT...   writes "<index> /dev/input/eventN" per device to OUTFILE, then reads stdin:
  <index> key CODE VALUE          EV_KEY + SYN_REPORT
  <index> abs CODE VALUE [...]    EV_ABS pairs + SYN_REPORT
  quit
Each device: an Xbox-360-like layout (buttons A B X Y TL TR SELECT START MODE THUMBL THUMBR, sticks X Y RX RY
-32768..32767 fuzz 16 flat 128, triggers Z RZ 0..255, hat HAT0X HAT0Y -1..1) on BUS_USB."""
import fcntl, os, select, struct, sys, time

LIFETIME = 60
UI_SET_EVBIT, UI_SET_KEYBIT, UI_SET_ABSBIT = 0x40045564, 0x40045565, 0x40045567
UI_DEV_SETUP, UI_ABS_SETUP, UI_DEV_CREATE, UI_DEV_DESTROY = 0x405C5503, 0x401C5504, 0x5501, 0x5502
UI_GET_SYSNAME = lambda n: 0x80000000 | (n << 16) | (0x55 << 8) | 44
EV_SYN, EV_KEY, EV_ABS, BUS_USB = 0, 1, 3, 3
KEYS = [304, 305, 307, 308, 310, 311, 314, 315, 316, 317, 318]
ABS = {0: (-32768, 32767, 16, 128), 1: (-32768, 32767, 16, 128), 3: (-32768, 32767, 16, 128), 4: (-32768, 32767, 16, 128),
       2: (0, 255, 0, 0), 5: (0, 255, 0, 0), 0x10: (-1, 1, 0, 0), 0x11: (-1, 1, 0, 0)}


def create(name, vendor, product):
    fd = os.open("/dev/uinput", os.O_WRONLY | os.O_NONBLOCK)
    for t in (EV_KEY, EV_ABS):
        fcntl.ioctl(fd, UI_SET_EVBIT, t)
    for k in KEYS:
        fcntl.ioctl(fd, UI_SET_KEYBIT, k)
    for code, (lo, hi, fuzz, flat) in ABS.items():
        fcntl.ioctl(fd, UI_SET_ABSBIT, code)
        fcntl.ioctl(fd, UI_ABS_SETUP, struct.pack("HHiiiiii", code, 0, 0, lo, hi, fuzz, flat, 0))
    fcntl.ioctl(fd, UI_DEV_SETUP, struct.pack("HHHH80sI", BUS_USB, vendor, product, 0x110, name.encode(), 0))
    fcntl.ioctl(fd, UI_DEV_CREATE)
    sysname = fcntl.ioctl(fd, UI_GET_SYSNAME(64), bytes(64)).split(b"\0")[0].decode()
    sysdir = "/sys/devices/virtual/input/" + sysname
    for _ in range(100):   # the event node and its group permissions (udev)
        ev = [e for e in os.listdir(sysdir) if e.startswith("event")] if os.path.isdir(sysdir) else []
        if ev and os.access("/dev/input/" + ev[0], os.R_OK):
            return fd, "/dev/input/" + ev[0]
        time.sleep(0.05)
    raise SystemExit("uinput: no event node for " + sysname)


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
            r, _, _ = select.select([sys.stdin], [], [], end - time.time())
            if not r:
                break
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
