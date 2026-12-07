// The reference HAL's Bluetooth module starts Android's Bluetooth audio provider in its process
// (default/bluetooth/ModuleBluetooth.cpp, createIBluetoothAudioProviderFactory of android.hardware.bluetooth.audio-impl).
// On the desktop Bluetooth audio is the sound server's (A2DP stays with PipeWire, AHL architecture §7): there is no provider,
// as on a device without Bluetooth audio, and the module logs that it could not make one.
#include <android/binder_status.h>

extern "C" binder_status_t createIBluetoothAudioProviderFactory() {
    return STATUS_NAME_NOT_FOUND;
}
