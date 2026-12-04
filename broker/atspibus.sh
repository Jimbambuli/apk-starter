#!/bin/bash
# atspibus.sh LAUNCHER: (win.sh part atspi, a desktop service of the test inside gui.sh's own session bus) AT-SPI's bus
# (at-spi-bus-launcher, org.a11y.Bus) and its registry (at-spi2-registryd next to the launcher, started here: the bus's own
# activation goes through the system's setuid helper on some distributions); both end with this script (TERM from gui.sh).
GSETTINGS_BACKEND=memory "$1" --launch-immediately &   # (its settings not into the user's dconf)
LP=$!
for i in $(seq 100); do
  A=$(gdbus call --session -d org.a11y.Bus -o /org/a11y/bus -m org.a11y.Bus.GetAddress 2>/dev/null) && break; sleep 0.1
done
A=${A#(\'}; A=${A%\',)}
echo "atspi bus $A"
GSETTINGS_BACKEND=memory AT_SPI_BUS_ADDRESS=$A "${1%/*}/at-spi2-registryd" &
RP=$!
trap 'kill $LP $RP 2>/dev/null; exit 0' TERM
wait
