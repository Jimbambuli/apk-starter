package ahl;

import android.bluetooth.*;
import android.content.AttributionSource;
import android.os.Parcel;
import android.os.ParcelUuid;
import android.os.RemoteException;
import java.util.*;

/**
 * The binders of the LE profiles whose state BlueZ has (LeAudioService, CsipSetCoordinatorService, HearingAidService):
 * which connected device has them, its coordinated set (org.bluez.DeviceSet1, BlueZ's csip plugin), the set's size. The audio
 * is the sound server's (PipeWire's bluez5: LE audio over BlueZ's bap plugin, ASHA hearing aids); choosing the active device,
 * volume, codecs and broadcasts are its business or BlueZ's, so they are not done here, as on a device whose policy keeps them.
 */
final class BluetoothProfiles {
    static final String PACS = uuid(0x1850), CSIS = uuid(0x1846), ASHA = uuid(0xfdf0);
    /** BlueZ's media UUIDs of LE audio (Media1.SupportedUUIDs): the sink and source PACs, the broadcast announcements */
    static final String PAC_SINK = uuid(0x2bc9), PAC_SOURCE = uuid(0x2bcb), BROADCAST_SOURCE = uuid(0x1852), BROADCAST_SINK = uuid(0x1851);
    static final String MEDIA = "org.bluez.Media1", SET = "org.bluez.DeviceSet1";
    static String uuid(int x) { return String.format("%08x-0000-1000-8000-00805f9b34fb", x); }

    final Bluetooth bt;
    final LeAudio leAudio = new LeAudio();
    final Csip csip = new Csip();
    final HearingAid hearingAid = new HearingAid();
    private final Map<String, Integer> groups = new HashMap<>();   // DeviceSet1 path -> group id, as long as the module lives
    BluetoothProfiles(Bluetooth bt) { this.bt = bt; }

    /** The media UUIDs BlueZ supports: LE audio only with ISO channels and the bap plugin */
    boolean media(String... any) {
        Object u = bt.bz.get(bt.bz.adapter(), MEDIA, "SupportedUUIDs");
        if (u instanceof List) for (Object x : (List<?>) u) for (String a : any) if (a.equalsIgnoreCase((String) x)) return true;
        return false;
    }
    boolean leAudio() { return media(PAC_SINK, PAC_SOURCE); }
    /** Coordinated sets: BlueZ's csip plugin on an adapter with LE */
    boolean csipSupported() { Object r = bt.bz.get(bt.bz.adapter(), Bluez.ADAPTER, "Roles"); return r instanceof List && ((List<?>) r).contains("central"); }
    /** ASHA: PipeWire's bluez5 streams to hearing aids over LE connection-oriented channels as a central */
    boolean hearingAidSupported() { return csipSupported(); }
    /** The service UUID by which a connected device has the profile */
    static String service(int profile) {
        return profile == BluetoothProfile.LE_AUDIO ? PACS : profile == BluetoothProfile.CSIP_SET_COORDINATOR ? CSIS : profile == BluetoothProfile.HEARING_AID ? ASHA : null;
    }

    /** The coordinated sets of a device (Device1.Sets: set path -> rank) as group ids */
    synchronized List<Integer> groups(String address) {
        List<Integer> l = new ArrayList<>();
        Object s = bt.bz.get(bt.bz.device(address), Bluez.DEVICE, "Sets");
        if (s instanceof Map) for (Object p : ((Map<?, ?>) s).keySet()) l.add(groups.computeIfAbsent((String) p, k -> groups.size() + 1));
        return l;
    }
    synchronized String set(int group) {
        for (Map.Entry<String, Integer> e : groups.entrySet()) if (e.getValue() == group) return e.getKey();
        return null;
    }
    List<BluetoothDevice> members(int profile, int group) {
        List<BluetoothDevice> l = new ArrayList<>();
        for (BluetoothDevice d : bt.profileDevices(profile, BluetoothProfile.STATE_CONNECTED)) if (groups(d.getAddress()).contains(group)) l.add(d);
        return l;
    }

    abstract class Base {
        final int profile;
        Base(int profile) { this.profile = profile; }
        boolean connect(AttributionSource s, String what) { return bt.connect(s, what); }
        public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { return bt.states(profile, s, BluetoothProfile.STATE_CONNECTED); }
        public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { return bt.states(profile, s, x); }
        public int getConnectionState(BluetoothDevice d, AttributionSource s) { return bt.profileState(profile, d, s); }
        /** The policy is the desktop's (BlueZ connects what it trusts) */
        public boolean setConnectionPolicy(BluetoothDevice d, int policy, AttributionSource s) { return bt.privileged(s, "setConnectionPolicy"); }
        public int getConnectionPolicy(BluetoothDevice d, AttributionSource s) {
            bt.privileged(s, "getConnectionPolicy");
            return BluetoothProfile.CONNECTION_POLICY_UNKNOWN;
        }
    }

    final class LeAudio extends IBluetoothLeAudio.Stub {
        final Base b = new Base(BluetoothProfile.LE_AUDIO) {};
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** connecting and the active device are the desktop's (BlueZ, the sound server) */
        public boolean connect(BluetoothDevice d, AttributionSource s) { bt.connect(s, "connect"); return false; }
        public boolean disconnect(BluetoothDevice d, AttributionSource s) { bt.connect(s, "disconnect"); return false; }
        public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { return b.getConnectedDevices(s); }
        public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { return b.getDevicesMatchingConnectionStates(x, s); }
        public int getConnectionState(BluetoothDevice d, AttributionSource s) { return b.getConnectionState(d, s); }
        public boolean setActiveDevice(BluetoothDevice d, AttributionSource s) { bt.connect(s, "setActiveDevice"); return false; }
        public List<BluetoothDevice> getActiveDevices(AttributionSource s) { bt.connect(s, "getActiveDevices"); return new ArrayList<>(); }
        public boolean setConnectionPolicy(BluetoothDevice d, int p, AttributionSource s) { return b.setConnectionPolicy(d, p, s); }
        public int getConnectionPolicy(BluetoothDevice d, AttributionSource s) { return b.getConnectionPolicy(d, s); }
        /** LeAudioService: the first connected member of the group */
        public BluetoothDevice getConnectedGroupLeadDevice(int group, AttributionSource s) {
            if (!bt.connect(s, "getConnectedGroupLeadDevice")) return null;
            List<BluetoothDevice> l = members(BluetoothProfile.LE_AUDIO, group);
            return l.isEmpty() ? null : l.get(0);
        }
        public BluetoothLeAudioCodecStatus getCodecStatus(int group, AttributionSource s) { bt.privileged(s, "getCodecStatus"); return null; }
        public void setCodecConfigPreference(int group, BluetoothLeAudioCodecConfig in, BluetoothLeAudioCodecConfig out, AttributionSource s) { bt.privileged(s, "setCodecConfigPreference"); }
        public void setBroadcastToUnicastFallbackGroup(int group, AttributionSource s) { bt.privileged(s, "setBroadcastToUnicastFallbackGroup"); }
        public int getBroadcastToUnicastFallbackGroup(AttributionSource s) { bt.privileged(s, "getBroadcastToUnicastFallbackGroup"); return BluetoothLeAudio.GROUP_ID_INVALID; }
        public void registerCallback(IBluetoothLeAudioCallback c, AttributionSource s) { bt.privileged(s, "registerCallback"); }
        public void unregisterCallback(IBluetoothLeAudioCallback c, AttributionSource s) { bt.privileged(s, "unregisterCallback"); }
        public void setCcidInformation(ParcelUuid u, int ccid, int context, AttributionSource s) { bt.privileged(s, "setCcidInformation"); }
        public void setInCall(boolean inCall, AttributionSource s) { bt.privileged(s, "setInCall"); }
        public void setInactiveForHfpHandover(BluetoothDevice d, AttributionSource s) { bt.privileged(s, "setInactiveForHfpHandover"); }
        /** The coordinated set of the device (LE audio groups are CSIP sets) */
        public int getGroupId(BluetoothDevice d, AttributionSource s) {
            if (!bt.connect(s, "getGroupId")) return BluetoothLeAudio.GROUP_ID_INVALID;
            List<Integer> g = groups(d.getAddress());
            return g.isEmpty() ? BluetoothLeAudio.GROUP_ID_INVALID : g.get(0);
        }
        public void setVolume(int volume, AttributionSource s) { bt.privileged(s, "setVolume"); }
        public boolean groupAddNode(int group, BluetoothDevice d, AttributionSource s) { return bt.privileged(s, "groupAddNode"); }
        public boolean groupRemoveNode(int group, BluetoothDevice d, AttributionSource s) { return bt.privileged(s, "groupRemoveNode"); }
        public int getAudioLocation(BluetoothDevice d, AttributionSource s) { bt.privileged(s, "getAudioLocation"); return BluetoothLeAudio.AUDIO_LOCATION_UNKNOWN; }
        public boolean isInbandRingtoneEnabled(AttributionSource s, int group) { bt.privileged(s, "isInbandRingtoneEnabled"); return false; }
        // broadcasts: the source is BlueZ's (bap broadcast source with the sound server), not an app's
        public void registerLeBroadcastCallback(IBluetoothLeBroadcastCallback c, AttributionSource s) { bt.privileged(s, "registerLeBroadcastCallback"); }
        public void unregisterLeBroadcastCallback(IBluetoothLeBroadcastCallback c, AttributionSource s) { bt.privileged(s, "unregisterLeBroadcastCallback"); }
        public void startBroadcast(BluetoothLeBroadcastSettings settings, AttributionSource s) { bt.privileged(s, "startBroadcast"); }
        public void stopBroadcast(int id, AttributionSource s) { bt.privileged(s, "stopBroadcast"); }
        public void updateBroadcast(int id, BluetoothLeBroadcastSettings settings, AttributionSource s) { bt.privileged(s, "updateBroadcast"); }
        public boolean isPlaying(int id, AttributionSource s) { return bt.privileged(s, "isPlaying"); }
        public List<BluetoothLeBroadcastMetadata> getAllBroadcastMetadata(AttributionSource s) { bt.privileged(s, "getAllBroadcastMetadata"); return new ArrayList<>(); }
        public int getMaximumNumberOfBroadcasts() { Bluetooth.enforcePrivileged(); return 0; }
        public int getMaximumStreamsPerBroadcast() { Bluetooth.enforcePrivileged(); return 0; }
        public int getMaximumSubgroupsPerBroadcast() { Bluetooth.enforcePrivileged(); return 0; }
        public boolean isBroadcastActive(AttributionSource s) { return bt.privileged(s, "isBroadcastActive"); }
    }

    final class Csip extends IBluetoothCsipSetCoordinator.Stub {
        final Base b = new Base(BluetoothProfile.CSIP_SET_COORDINATOR) {};
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { List<BluetoothDevice> l = b.getConnectedDevices(s); Bluetooth.enforcePrivileged(); return l; }
        public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { List<BluetoothDevice> l = b.getDevicesMatchingConnectionStates(x, s); Bluetooth.enforcePrivileged(); return l; }
        public int getConnectionState(BluetoothDevice d, AttributionSource s) { int r = b.getConnectionState(d, s); Bluetooth.enforcePrivileged(); return r; }
        public boolean setConnectionPolicy(BluetoothDevice d, int p, AttributionSource s) { return b.setConnectionPolicy(d, p, s); }
        public int getConnectionPolicy(BluetoothDevice d, AttributionSource s) { return b.getConnectionPolicy(d, s); }
        /** CsipSetCoordinatorService: the groups of a service UUID; BlueZ's sets are those of CSIS */
        public List getAllGroupIds(ParcelUuid u, AttributionSource s) {
            bt.privileged(s, "getAllGroupIds");
            Set<Integer> l = new TreeSet<>();
            if (u == null || CSIS.equalsIgnoreCase(u.toString())) for (String a : bt.addresses()) l.addAll(groups(a));
            return new ArrayList<>(l);
        }
        public Map getGroupUuidMapByDevice(BluetoothDevice d, AttributionSource s) {
            bt.privileged(s, "getGroupUuidMapByDevice");
            Map<Integer, ParcelUuid> m = new HashMap<>();
            for (int g : groups(d.getAddress())) m.put(g, ParcelUuid.fromString(CSIS));
            return m;
        }
        public int getDesiredGroupSize(int group, AttributionSource s) {
            bt.privileged(s, "getDesiredGroupSize");
            String p = set(group);
            return p == null ? IBluetoothCsipSetCoordinator.CSIS_GROUP_SIZE_UNKNOWN : bt.bz.num(p, SET, "Size", IBluetoothCsipSetCoordinator.CSIS_GROUP_SIZE_UNKNOWN);
        }
        /** Locking a set is BlueZ's (when it connects the set), not for apps */
        public ParcelUuid lockGroup(int group, IBluetoothCsipSetCoordinatorLockCallback c, AttributionSource s) { bt.privileged(s, "lockGroup"); return null; }
        public void unlockGroup(ParcelUuid lock, AttributionSource s) { bt.privileged(s, "unlockGroup"); }
    }

    final class HearingAid extends IBluetoothHearingAid.Stub {
        final Base b = new Base(BluetoothProfile.HEARING_AID) {};
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public boolean connect(BluetoothDevice d, AttributionSource s) { return bt.privileged(s, "connect"); }
        public boolean disconnect(BluetoothDevice d, AttributionSource s) { return bt.privileged(s, "disconnect"); }
        public List<BluetoothDevice> getConnectedDevices(AttributionSource s) { return b.getConnectedDevices(s); }
        public List<BluetoothDevice> getDevicesMatchingConnectionStates(int[] x, AttributionSource s) { return b.getDevicesMatchingConnectionStates(x, s); }
        public int getConnectionState(BluetoothDevice d, AttributionSource s) { return b.getConnectionState(d, s); }
        public boolean setActiveDevice(BluetoothDevice d, AttributionSource s) { bt.connect(s, "setActiveDevice"); return false; }
        public List<BluetoothDevice> getActiveDevices(AttributionSource s) { bt.connect(s, "getActiveDevices"); return new ArrayList<>(); }
        public boolean setConnectionPolicy(BluetoothDevice d, int p, AttributionSource s) { return b.setConnectionPolicy(d, p, s); }
        public int getConnectionPolicy(BluetoothDevice d, AttributionSource s) { return b.getConnectionPolicy(d, s); }
        public void setVolume(int volume, AttributionSource s) { bt.privileged(s, "setVolume"); }
        /** The read-only properties come from the device's ASHA characteristic, which the sound server reads */
        public long getHiSyncId(BluetoothDevice d, AttributionSource s) { bt.privileged(s, "getHiSyncId"); return BluetoothHearingAid.HI_SYNC_ID_INVALID; }
        public int getDeviceSide(BluetoothDevice d, AttributionSource s) { bt.connect(s, "getDeviceSide"); return BluetoothHearingAid.SIDE_UNKNOWN; }
        public int getDeviceMode(BluetoothDevice d, AttributionSource s) { bt.connect(s, "getDeviceMode"); return BluetoothHearingAid.MODE_UNKNOWN; }
        public BluetoothHearingAid.AdvertisementServiceData getAdvertisementServiceData(BluetoothDevice d, AttributionSource s) { bt.privileged(s, "getAdvertisementServiceData"); return null; }
    }
}
