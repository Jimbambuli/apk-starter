# WebView provider: the Chromium WebView APK prebuilt from AOSP external/chromium-webview (unchanged).
DEPS=""
APK=${WEGC_WEBVIEW_APK:-$X/external/chromium-webview/141.0.7366.2/x86_64/webview.apk}
keytext() { echo "apk $(basename $(dirname $(dirname $APK)))"; sha256sum < $APK; }
build() { cp -a --reflink=auto $APK $OUT/webview.apk; }
