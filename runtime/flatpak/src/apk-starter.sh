#!/bin/sh
# apk-starter in the Flatpak: the command line of the tree in /app/wegc
WEGC_TREE=/app/wegc exec bash /app/wegc/broker/apk-starter "$@"
