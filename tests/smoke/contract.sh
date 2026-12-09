#!/bin/bash
# Smoke test "contract": what apps expect of the system beside their window, as on a device (draft 7.3 §7: no gaps), on the
# driver world.sh in a desktop session of its own (Settings' page is a window). The app io.github.jimbambuli.ahl.contract (public SDK calls only), installed through
# PackageManagerService and started through ActivityManagerService:
#  - SearchManager: getSystemService(SEARCH_SERVICE) gives one (SearchManagerService, started where SystemServer starts it);
#  - DropBoxManager: there and answering; the system's own entries reach DropBoxManagerService (dumpsys dropbox);
#  - ClipboardManager: a clip the app sets is there (ClipboardService; the desktop's clipboard is not connected);
#  - the system's page of the app (Settings.ACTION_APPLICATION_DETAILS_SETTINGS): AOSP's Settings handles it, the app starts
#    it, Settings' activity is shown (its first frame) and its process does not crash;
#  - KeyChainService (the KeyChain app): it resolves as DevicePolicyManagerService resolves it (no "could not resolve");
#  - the services of a device without the hardware: LocationManager with the providers passive and fused (AOSP's
#    FusedLocation, without a GNSS or network source), CameraManager with 0
#    cameras and cameraserver there (no "Camera service is unavailable"), gpuservice there (no "Failed to get gpu service"),
#    BiometricManager: BIOMETRIC_ERROR_NO_HARDWARE (12, not 1: no service), TextServicesManager;
#  - the flag storage: AconfigPackage.load of a package of the system and of a mainline module (conscrypt) in the app;
#  - PermissionController's page of the app's permissions (MANAGE_APP_PERMISSIONS, as Settings opens it; from the shell,
#    which holds GRANT_RUNTIME_PERMISSIONS) is shown and its process does not crash (LocationManager).
# usage: contract.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $(readlink -f $0))/world.sh; world_init "$1" "$2" desktop -- "$@"
P=io.github.jimbambuli.ahl.contract
world_start
install_apks $B/contract.apk
start main $P/.Main
waitfor 'CONTRACT details (started|failed)' 30
waitfor 'Displayed com.android.settings/' 30
sleep 2
spectacle -b -n -f -o $O/shot.png > /dev/null 2>&1   # Settings' page as the desktop shows it (for a look, not checked)
sh package query-services -a android.security.IKeyChainService > $O/keychain.txt 2>&1
sh activity start-activity -W -a android.intent.action.MANAGE_APP_PERMISSIONS --es android.intent.extra.PACKAGE_NAME $P > $O/start-permissions.txt 2>&1
waitfor 'Displayed com.android.permissioncontroller/' 30
sleep 3
dumpsys dropbox > $O/dropbox.txt 2>&1
dumpsys activity activities > $O/activities.txt 2>&1
world_stop
applog $P > $O/app.log; applog com.android.settings > $O/settings.log; applog com.android.permissioncontroller > $O/permissioncontroller.log
chk "SearchManager: getSystemService(SEARCH_SERVICE) gives one" "grep -q 'CONTRACT search true' $O/app.log"
chk "DropBoxManager: there and answering" "grep -q 'CONTRACT dropbox true tag ' $O/app.log"
chk "... the system's entries reach DropBoxManagerService" "grep -qE '^[0-9-]+ [0-9:.]+ system_server_' $O/dropbox.txt"
chk "ClipboardManager: a clip set is there (ClipboardService)" "grep -q 'CONTRACT clipboard true' $O/app.log"
chk "the app's details page: AOSP's Settings handles it" "grep -q 'CONTRACT details page com.android.settings/' $O/app.log"
chk "... the app starts it, Settings' activity is shown" "grep -q 'CONTRACT details started' $O/app.log && grep -q 'Displayed com.android.settings/' $L"
chk "... Settings' process does not crash" "[ -s $O/settings.log ] && ! grep -q 'FATAL EXCEPTION' $O/settings.log"
chk "KeyChainService resolves (the KeyChain app)" "grep -q 'name=com.android.keychain.KeyChainService' $O/keychain.txt && ! grep -q 'could not resolve KeyChainService' $L"
chk "LocationManager: there, providers passive and fused (FusedLocation, no source)" "grep -q 'CONTRACT location true providers \[passive, fused\]' $O/app.log"
chk "CameraManager: 0 cameras, cameraserver there" "grep -q 'CONTRACT camera true ids 0' $O/app.log && ! grep -q 'Camera service is unavailable' $O/app.log"
chk "gpuservice there (GraphicsEnv)" "! grep -qE 'Failed to get gpu service|No GPU service' $O/app.log"
chk "BiometricManager: no hardware (BiometricService, AuthService)" "grep -q 'CONTRACT biometric true canAuthenticate 12' $O/app.log"
chk "TextServicesManager there" "grep -q 'CONTRACT textservices true' $O/app.log"
chk "flag storage: a package of the system" "grep -q 'CONTRACT aconfig android.permission.flags true' $O/app.log"
chk "... and of a mainline module" "grep -q 'CONTRACT aconfig com.android.org.conscrypt.net.flags true' $O/app.log"
chk "PermissionController's page of the app's permissions is shown" "grep -q 'Displayed com.android.permissioncontroller/' $L"
chk "... its process does not crash" "[ -s $O/permissioncontroller.log ] && ! grep -q 'FATAL EXCEPTION' $O/permissioncontroller.log"
world_end
