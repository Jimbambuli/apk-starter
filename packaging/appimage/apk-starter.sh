#!/bin/sh
# bin/apk-starter of the AppImage, the program quick-sharun's AppRun.sh starts: apprun.py with the bundled Python
exec "$APPDIR/bin/python3" -I "$APPDIR/apprun.py" "$@"
