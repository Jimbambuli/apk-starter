package probe;

import android.app.PendingIntent;
import android.content.Intent;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbConfiguration;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * UsbService ("usb"), host side: the host's USB devices as UsbHostManager lists them (no hubs), read from sysfs
 * (/sys/bus/usb/devices: the raw descriptors of all configurations, the strings the kernel read); devices are never opened.
 * Nobody grants a permission here (no dialog; in the Flatpak sandbox no device node is reachable either): requests are
 * answered "not granted", openDevice and the serial number refuse as UsbService does without permission. No accessory, no
 * gadget functions, no ports.
 */
final class Usb extends android.hardware.usb.IUsbManager.Stub {
    static final File DEVICES = new File("/sys/bus/usb/devices");

    @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    static String text(File dir, String name) {
        try { String s = Files.readString(new File(dir, name).toPath()).trim(); return s.isEmpty() ? null : s; } catch (Exception e) { return null; }
    }
    static int u8(byte[] b, int i) { return b[i] & 0xff; }
    static int u16(byte[] b, int i) { return u8(b, i) | u8(b, i + 1) << 8; }

    /** One device from its sysfs directory, or null (hubs, unreadable or short descriptors). */
    static UsbDevice device(File dir) {
        String bus = text(dir, "busnum"), dev = text(dir, "devnum");
        byte[] d;
        try { d = Files.readAllBytes(new File(dir, "descriptors").toPath()); } catch (Exception e) { return null; }
        if (bus == null || dev == null || d.length < 18 || d[1] != 1 || u8(d, 4) == UsbConstants_HUB) return null;
        String name = String.format("/dev/bus/usb/%03d/%03d", Integer.parseInt(bus), Integer.parseInt(dev));
        int rel = u16(d, 12);   // UsbDeviceDescriptor.getDeviceReleaseString
        String version = String.format("%d.%d%d", (rel >> 12 & 0xf) * 10 + (rel >> 8 & 0xf), rel >> 4 & 0xf, rel & 0xf);
        // names of the current configuration and its interfaces: what the kernel read (sysfs)
        String curConfig = text(dir, "bConfigurationValue"), confName = text(dir, "configuration");
        List<UsbConfiguration> configs = new ArrayList<>();
        List<UsbInterface> ifaces = null;
        List<UsbEndpoint> eps = null;
        UsbConfiguration conf = null;
        UsbInterface iface = null;
        boolean playback = false, capture = false, midi = false, video = false;
        int cur = -1;
        for (int i = 18; i + 2 <= d.length && u8(d, i) >= 2 && i + u8(d, i) <= d.length; i += u8(d, i)) {
            int len = u8(d, i), type = u8(d, i + 1);
            if (type == 2 && len >= 9) {        // configuration
                flush(conf, ifaces, iface, eps);
                cur = u8(d, i + 5);
                conf = new UsbConfiguration(cur, String.valueOf(cur).equals(curConfig) ? confName : null, u8(d, i + 7), u8(d, i + 8));
                configs.add(conf); ifaces = new ArrayList<>(); iface = null; eps = null;
            } else if (type == 4 && len >= 9 && conf != null) {   // interface
                if (iface != null) { iface.setEndpoints(eps.toArray(new UsbEndpoint[0])); ifaces.add(iface); }
                int num = u8(d, i + 2), alt = u8(d, i + 3), cls = u8(d, i + 5), sub = u8(d, i + 6);
                String in = String.valueOf(cur).equals(curConfig) ? text(new File(dir, dir.getName() + ":" + cur + "." + num), "interface") : null;
                iface = new UsbInterface(num, alt, in, cls, sub, u8(d, i + 7)); eps = new ArrayList<>();
                midi |= cls == 1 && sub == 3; video |= cls == 14;
            } else if (type == 5 && len >= 7 && iface != null) {  // endpoint
                int addr = u8(d, i + 2);
                eps.add(new UsbEndpoint(addr, u8(d, i + 3), u16(d, i + 4), u8(d, i + 6)));
                if (iface.getInterfaceClass() == 1 && iface.getInterfaceSubclass() == 2) {   // audio streaming
                    if ((addr & 0x80) != 0) capture = true; else playback = true;
                }
            }
        }
        flush(conf, ifaces, iface, eps);
        UsbDevice.Builder b = new UsbDevice.Builder(name, u16(d, 8), u16(d, 10), u8(d, 4), u8(d, 5), u8(d, 6), text(dir, "manufacturer"),
                text(dir, "product"), version, configs.toArray(new UsbConfiguration[0]), text(dir, "serial"), playback, capture, midi, false, video);
        return b.build(new Serial(b.serialNumber));
    }
    static final int UsbConstants_HUB = android.hardware.usb.UsbConstants.USB_CLASS_HUB;
    private static void flush(UsbConfiguration conf, List<UsbInterface> ifaces, UsbInterface iface, List<UsbEndpoint> eps) {
        if (conf == null) return;
        if (iface != null) { iface.setEndpoints(eps.toArray(new UsbEndpoint[0])); ifaces.add(iface); }
        conf.setInterfaces(ifaces.toArray(new UsbInterface[0]));
    }

    /** UsbSerialReader: the serial number only with the device's permission (or MANAGE_USB) from Android 10 on. */
    static final class Serial extends android.hardware.usb.IUsbSerialReader.Stub {
        final String serial;
        Serial(String s) { serial = s; }
        public String getSerial(String pkg) {
            int uid = Binder.getCallingUid();
            Pm.Pkg k = Broker.pm.forUid(uid);
            if (k == null || !k.p.packageName.equals(pkg)) throw new SecurityException("package " + pkg + " does not belong to " + uid);
            if (k.p.applicationInfo.targetSdkVersion >= android.os.Build.VERSION_CODES.Q && !Bluetooth.granted(android.Manifest.permission.MANAGE_USB, uid))
                throw new SecurityException("User has not given " + uid + "/" + pkg + " permission to access device");
            return serial;
        }
    }

    static List<UsbDevice> devices() {
        List<UsbDevice> l = new ArrayList<>();
        File[] all = DEVICES.listFiles();
        if (all != null) for (File f : all) if (!f.getName().contains(":")) { UsbDevice u = device(f); if (u != null) l.add(u); }
        return l;
    }
    public void getDeviceList(Bundle out) { for (UsbDevice u : devices()) out.putParcelable(u.getDeviceName(), u); }
    public ParcelFileDescriptor openDevice(String name, String pkg) {
        for (UsbDevice u : devices()) if (u.getDeviceName().equals(name))
            throw new SecurityException("User has not given " + Binder.getCallingUid() + "/" + pkg + " permission to access device " + name);
        throw new IllegalArgumentException("device " + name + " does not exist or is restricted");
    }
    public boolean hasDevicePermission(UsbDevice dev, String pkg) { return false; }
    public boolean hasDevicePermissionWithIdentity(UsbDevice dev, String pkg, int pid, int uid) { return false; }
    public boolean hasAccessoryPermission(UsbAccessory a) { return false; }
    public boolean hasAccessoryPermissionWithIdentity(UsbAccessory a, int pid, int uid) { return false; }
    public void requestDevicePermission(UsbDevice dev, String pkg, PendingIntent pi) {
        deny(pi, new Intent().putExtra(UsbManager.EXTRA_DEVICE, dev));
    }
    public void requestAccessoryPermission(UsbAccessory a, String pkg, PendingIntent pi) {
        deny(pi, new Intent().putExtra(UsbManager.EXTRA_ACCESSORY, a));
    }
    static void deny(PendingIntent pi, Intent i) {
        PendingIntents.Pir t = pi == null ? null : PendingIntents.pir(pi.getTarget());
        if (t != null) t.sendInner(0, i.putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false), null, null, null, null);
    }
    public UsbAccessory getCurrentAccessory() { return null; }
    // the gadget side and the ports: MANAGE_USB, as UsbService; then none
    public boolean isFunctionEnabled(String f) { RuntimePermissions.enforce(android.Manifest.permission.MANAGE_USB, "isFunctionEnabled"); return false; }
    public long getCurrentFunctions() { RuntimePermissions.enforce(android.Manifest.permission.MANAGE_USB, "getCurrentFunctions"); return UsbManager.FUNCTION_NONE; }
    public List<android.hardware.usb.ParcelableUsbPort> getPorts() { RuntimePermissions.enforce(android.Manifest.permission.MANAGE_USB, "getPorts"); return new ArrayList<>(); }
    // UsbPortManager without ports: an operation on a port id it does not know
    static void noPort(String method, android.hardware.usb.IUsbOperationInternal cb) {
        RuntimePermissions.enforce(android.Manifest.permission.MANAGE_USB, method);
        try { if (cb != null) cb.onOperationComplete(android.hardware.usb.UsbOperationInternal.USB_OPERATION_ERROR_PORT_MISMATCH); }
        catch (android.os.RemoteException e) {}
    }
    public android.hardware.usb.UsbPortStatus getPortStatus(String id) { RuntimePermissions.enforce(android.Manifest.permission.MANAGE_USB, "getPortStatus"); return null; }
    public void resetUsbPort(String id, int op, android.hardware.usb.IUsbOperationInternal cb) { noPort("resetUsbPort", cb); }
    public boolean enableUsbData(String id, boolean on, int op, android.hardware.usb.IUsbOperationInternal cb) { noPort("enableUsbData", cb); return false; }
    public void enableUsbDataWhileDocked(String id, int op, android.hardware.usb.IUsbOperationInternal cb) { noPort("enableUsbDataWhileDocked", cb); }
    public void enableLimitPowerTransfer(String id, boolean limit, int op, android.hardware.usb.IUsbOperationInternal cb) { noPort("enableLimitPowerTransfer", cb); }
}
