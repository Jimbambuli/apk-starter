package ahl;

import android.apex.*;
import java.util.ArrayList;
import java.util.List;

/**
 * apexd's service ("apexservice") for the APEX packages of the device world, which components/device.sh unpacked to /apex as
 * apexd activates them (no loop devices here). The packages are those of /apex/apex-info-list.xml, as apexd writes it; no
 * staged sessions, no snapshots: installing an APEX is not supported.
 */
final class ApexService extends IApexService.Stub {
    private final ApexInfo[] active;

    ApexService(String infoList) throws Exception {
        List<ApexInfo> r = new ArrayList<>();
        StringBuilder other = new StringBuilder();
        org.w3c.dom.NodeList l = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new java.io.File(infoList)).getElementsByTagName("apex-info");
        for (int i = 0; i < l.getLength(); i++) {
            org.w3c.dom.Element e = (org.w3c.dom.Element) l.item(i);
            ApexInfo a = new ApexInfo();
            a.moduleName = e.getAttribute("moduleName");
            a.modulePath = e.getAttribute("modulePath");
            a.preinstalledModulePath = e.getAttribute("preinstalledModulePath");
            a.versionCode = Long.parseLong(e.getAttribute("versionCode"));
            a.versionName = e.getAttribute("versionName");
            a.isFactory = Boolean.parseBoolean(e.getAttribute("isFactory"));
            a.isActive = Boolean.parseBoolean(e.getAttribute("isActive"));
            a.partition = ApexInfo.Partition.class.getField(e.getAttribute("partition")).getByte(null);   // SYSTEM, VENDOR, ...
            if (a.partition != ApexInfo.Partition.SYSTEM) other.append(", ").append(a.moduleName).append(' ').append(e.getAttribute("partition"));
            r.add(a);
        }
        active = r.toArray(new ApexInfo[0]);
        D.log("system services: apexservice with " + active.length + " active packages" + other);
    }

    public void submitStagedSession(ApexSessionParams p, ApexInfoList l) {}
    public void markStagedSessionReady(int id) {}
    public void markStagedSessionSuccessful(int id) {}
    public ApexSessionInfo[] getSessions() { return new ApexSessionInfo[0]; }
    public ApexSessionInfo getStagedSessionInfo(int id) { return null; }
    public ApexInfo[] getStagedApexInfos(ApexSessionParams p) { return new ApexInfo[0]; }
    public ApexInfo[] getActivePackages() { return active; }
    public ApexInfo[] getAllPackages() { return active; }
    public void abortStagedSession(int id) {}
    public void revertActiveSessions() {}
    public void snapshotCeData(int u, int r, String n) {}
    public void restoreCeData(int u, int r, String n) {}
    public void destroyDeSnapshots(int r) {}
    public void destroyCeSnapshots(int u, int r) {}
    public void destroyCeSnapshotsNotSpecified(int u, int[] r) {}
    public void unstagePackages(List<String> p) {}
    public void stagePackages(List<String> p) {}
    public void resumeRevertIfNeeded() {}
    public void recollectPreinstalledData() {}
    public void markBootCompleted() {}
    public long calculateSizeForCompressedApex(CompressedApexInfoList l) { return 0; }
    public void reserveSpaceForCompressedApex(CompressedApexInfoList l) {}
    public ApexInfo installAndActivatePackage(String p, boolean f) { return null; }
}
