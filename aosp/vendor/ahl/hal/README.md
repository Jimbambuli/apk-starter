# HAL in AHL

How a hardware abstraction layer of Android runs in AHL, shown by the first one: the light HAL. The pattern is the same
for every AIDL HAL and native daemon that follows.

## The rule

The AOSP side stays unchanged: the system service (here `LightsService` of services.jar) is AOSP's own, hosted in the
broker, and the HAL process is the binary of AOSP's x86_64 device build (bionic), as a device would run it. AHL only
provides what init, servicemanager and the kernel provide on a device. Where a HAL must reach Linux (sysfs, D-Bus,
PipeWire ...), that is a HAL implementation of its own; the services above it do not change.

## The pieces

| On a device | In AHL |
|---|---|
| init starts `class hal` services of `/vendor/etc/init/*.rc` at boot | `ahl.Hals` starts them on the first lookup of a declared instance (as servicemanager's `tryStartService`), each with `broker/box.sh hal` in a sandbox of its own: `/system` and `/vendor` of the device build, no network, nothing of the user, uid of the rc file's `user` |
| VINTF manifest: `isDeclared` | `ahl.Hals.declared`: the AIDL instances of `/vendor/etc/vintf/manifest/*.xml` |
| servicemanager on `/dev/binder` | the broker's service manager (`Broker.Sm`) on a socket of its own per HAL process, at `/dev/socket/rpc_servicemanager` in its sandbox (libbinder's UDS service manager, RPC binder); every call carries the HAL's uid |
| SELinux `add` check of servicemanager | only declared instances, only from a HAL process with that uid (`Hals.add`) |
| init's property area | `ahl_property_area` (this directory) makes it once from the device build's build.prop files: `box.sh properties` |
| property files owned by root (init) | patches `bionic-0001`, `system-core-0004`: the property area and `property_info` may also belong to the reading process's own uid (an unprivileged user namespace maps one uid, nobody is root; in a Flatpak every process has the user's uid) |
| one libbinder of the system partition on both ends | patch `frameworks-native-0008`: the host build's Parcel header is the system's (`SYST`), as the device build's processes write it (`UNKN` before: every call of a HAL was refused as "Mixing copies of libbinder") |
| kernel binder thread pool | patch `frameworks-native-0007`: the UDS service manager session takes incoming calls, `joinThreadPool` waits, `ProcessState` goes on without `/dev/binder` when the UDS socket is there |

The device build's files come from `components/aosp.sh` (`DEVICE`, `DEVICE_MODULES`, `device_world`): the named programs,
rc and manifest files, and the libraries they need, into `system/device/{system,vendor}` of the tree. bionic comes from the
runtime APEX's bootstrap copies; there is no APEX and no `ld.config.txt`, the linker's default paths find everything.

## Adding a HAL (Welle 1 and later)

1. Add its device module to `DEVICE_MODULES` and its program, rc and manifest file to `DEVICE` (components/aosp.sh).
2. If its rc file's `user` is not in `Hals.AID` yet, add the uid of `android_filesystem_config.h`.
3. Host the AOSP service that uses it unchanged in the broker (`Broker.LAZY`, `SystemServices.start`), remove the
   broker's own version of that service in the same change.
4. A smoke part that shows the AOSP service answering from the HAL (tests/smoke/modules.sh `hal`), and the CTS module
   of the subsystem.

A HAL that needs Linux libraries (glibc: PipeWire, D-Bus) is not an unchanged device binary; it is AHL's own
implementation of the AIDL interface and needs its own decision on how it is built.
