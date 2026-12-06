package io.github.jimbambuli.ahl.hwtest;

import android.app.PendingIntent;
import android.content.*;
import android.hardware.usb.*;

/** UsbManager: the devices of /sys (hw.sh: a fake one; only listed, never opened), a permission request, its refusal. */
final class Usb {
    static final String ACTION = "io.github.jimbambuli.ahl.hwtest.USB_PERMISSION";
    static void start(Main m) {
        UsbManager u = m.getSystemService(UsbManager.class);
        java.util.Map<String, UsbDevice> all = u.getDeviceList();
        Main.log("usb " + all.size() + " devices");
        if (all.isEmpty()) return;
        UsbDevice d = all.values().iterator().next();
        StringBuilder b = new StringBuilder();
        for (int c = 0; c < d.getConfigurationCount(); c++) {
            UsbConfiguration k = d.getConfiguration(c);
            b.append(" config ").append(k.getId());
            for (int i = 0; i < k.getInterfaceCount(); i++) {
                UsbInterface f = k.getInterface(i);
                b.append(" [").append(f.getId()).append(' ').append(f.getInterfaceClass()).append(' ').append(f.getName());
                for (int e = 0; e < f.getEndpointCount(); e++) {
                    UsbEndpoint p = f.getEndpoint(e);
                    b.append(' ').append(p.getAddress()).append('/').append(p.getAttributes()).append('/').append(p.getMaxPacketSize());
                }
                b.append(']');
            }
        }
        Main.log("usb first " + d.getDeviceName() + " " + d.getVendorId() + ":" + d.getProductId() + " class " + d.getDeviceClass() + " " + d.getManufacturerName()
                + " " + d.getProductName() + " " + d.getVersion() + b + " same " + all.get(d.getDeviceName()).equals(d));
        String serial;
        try { serial = "read " + d.getSerialNumber(); } catch (SecurityException e) { serial = "refused"; }
        String open = "gave " + u.openDevice(d);   // null: UsbManager catches the SecurityException
        Main.log("usb permission " + u.hasPermission(d) + " open " + open + " serial " + serial);
        m.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                Main.log("usb answer granted " + i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true) + " device "
                        + d.equals(i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class)));
            }
        }, new IntentFilter(ACTION), Context.RECEIVER_EXPORTED);
        u.requestPermission(d, PendingIntent.getBroadcast(m, 0, new Intent(ACTION).setPackage(m.getPackageName()), PendingIntent.FLAG_MUTABLE));
    }
}
