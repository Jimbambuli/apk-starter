package android.net.connectivity.android.net;
// framework-connectivity's NetworkAndAgentRegistryParcelable as the module's jarjar renamed it (registerNetworkAgent's result)
public class NetworkAndAgentRegistryParcelable implements android.os.Parcelable {
    public android.net.Network network;
    public android.net.INetworkAgentRegistry registry;
    public int describeContents() { return 0; }
    public void writeToParcel(android.os.Parcel p, int f) { }
}
