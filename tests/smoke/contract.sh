#!/bin/bash
# Smoke test "contract": what apps expect of the system beside their window, as on a device (draft 7.3 §7: no gaps), on the
# driver world.sh in a desktop session of its own (Settings' page is a window). The app io.github.jimbambuli.ahl.contract (public SDK calls only), installed through
# PackageManagerService and started through ActivityManagerService:
#  - SearchManager: getSystemService(SEARCH_SERVICE) gives one (SearchManagerService, started where SystemServer starts it);
#  - DropBoxManager: there and answering; the system's own entries reach DropBoxManagerService (dumpsys dropbox);
#  - ClipboardManager: a clip the app sets is there (ClipboardService; the desktop's clipboard is not connected);
#  - the system's page of the app (Settings.ACTION_APPLICATION_DETAILS_SETTINGS): AOSP's Settings handles it, the app starts
#    it, Settings' activity is shown (its first frame) and its process does not crash;
#  - KeyChainService (the KeyChain app): it resolves as DevicePolicyManagerService resolves it (no "could not resolve").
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
dumpsys dropbox > $O/dropbox.txt 2>&1
dumpsys activity activities > $O/activities.txt 2>&1
world_stop
applog $P > $O/app.log; applog com.android.settings > $O/settings.log
chk "SearchManager: getSystemService(SEARCH_SERVICE) gives one" "grep -q 'CONTRACT search true' $O/app.log"
chk "DropBoxManager: there and answering" "grep -q 'CONTRACT dropbox true tag ' $O/app.log"
chk "... the system's entries reach DropBoxManagerService" "grep -qE '^[0-9-]+ [0-9:.]+ system_server_' $O/dropbox.txt"
chk "ClipboardManager: a clip set is there (ClipboardService)" "grep -q 'CONTRACT clipboard true' $O/app.log"
chk "the app's details page: AOSP's Settings handles it" "grep -q 'CONTRACT details page com.android.settings/' $O/app.log"
chk "... the app starts it, Settings' activity is shown" "grep -q 'CONTRACT details started' $O/app.log && grep -q 'Displayed com.android.settings/' $L"
chk "... Settings' process does not crash" "[ -s $O/settings.log ] && ! grep -q 'FATAL EXCEPTION' $O/settings.log"
chk "KeyChainService resolves (the KeyChain app)" "grep -q 'name=com.android.keychain.KeyChainService' $O/keychain.txt && ! grep -q 'could not resolve KeyChainService' $L"
world_end
