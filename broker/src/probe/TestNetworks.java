package probe;

import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.TestNetworkInterface;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

/**
 * TestNetworkManager's service (ConnectivityManager.startOrGetTestNetworkService, as TestNetworkService): TUN/TAP
 * interfaces for the instrumentation of the shell (MANAGE_TEST_NETWORKS). Only in the CTS setup (WEGC_TEST_TAPS): it
 * makes persistent devices testtapN/testtunN beforehand in a network namespace of its own, owned by the broker's uid,
 * which the broker attaches to without CAP_NET_ADMIN (the broker has no capabilities; creating a device, adding an
 * address or bringing it up would need it, so the devices come up and without addresses: IPv6 link-local only, as
 * createTapInterface() makes them). The networks on them are NetworkAgents of the test (Connectivity.registerNetworkAgent).
 * Not here: addresses (createInterface with LinkAddresses), carrier control, setupTestNetwork (an agent in the system server).
 */
final class TestNetworks extends android.net.connectivity.android.net.ITestNetworkManager.Stub {
    static final String TAPS = System.getenv("WEGC_TEST_TAPS");   // the number of devices of each kind the setup made
    private static native int nAttach(String name, boolean tun);

    static void enforce() {   // TestNetworkService.enforceTestNetworkPermissions
        if (Am.checkComponentPermission(android.Manifest.permission.MANAGE_TEST_NETWORKS, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true)
                != android.content.pm.PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("uid " + Binder.getCallingUid() + " does not have android.permission.MANAGE_TEST_NETWORKS (TestNetworkService)");
    }

    /** The next free device of the kind (TestNetworkService names them testtapN, testtunN as well): attached is busy. */
    public TestNetworkInterface createInterface(boolean isTun, boolean hasCarrier, boolean bringUp, boolean noDelay, LinkAddress[] addrs, String iface) {
        enforce();
        if (addrs != null && addrs.length > 0) throw new UnsupportedOperationException("test interfaces with addresses need CAP_NET_ADMIN, which the broker does not have");
        int n = TAPS == null ? 0 : Integer.parseInt(TAPS);
        String prefix = isTun ? android.net.TestNetworkManager.TEST_TUN_PREFIX : android.net.TestNetworkManager.TEST_TAP_PREFIX;
        int err = -19;   // ENODEV: no device the setup made
        for (int i = 0; i < n; i++) {
            String name = iface != null ? iface : prefix + i;
            int fd = nAttach(name, isTun);
            if (fd >= 0) {
                D.log("broker: test network interface " + name);
                return new TestNetworkInterface(ParcelFileDescriptor.adoptFd(fd), name);
            }
            err = fd;
            if (iface != null || fd != -16) break;   // EBUSY: attached, the next one
        }
        throw new IllegalStateException("no test interface (" + (iface != null ? iface : prefix + "N") + "): errno " + -err
                + "; only persistent devices of the CTS setup (WEGC_TEST_TAPS) can be attached without CAP_NET_ADMIN");
    }
    public void setCarrierEnabled(TestNetworkInterface iface, boolean enabled) {
        enforce(); throw new UnsupportedOperationException("carrier of a test interface: needs CAP_NET_ADMIN");
    }
    public void setupTestNetwork(String iface, LinkProperties lp, boolean metered, int[] admins, IBinder b) {
        enforce(); throw new UnsupportedOperationException("setupTestNetwork: no network agent of the system server here");
    }
    public void teardownTestNetwork(int netId) { enforce(); throw new UnsupportedOperationException("teardownTestNetwork"); }
}
