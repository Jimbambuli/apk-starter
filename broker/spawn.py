# spawn.py SOCKET CMD... : (box-flatpak.sh) runs CMD (flatpak-spawn) with an O_PATH descriptor of SOCKET on fd 5 (the app connects to it
# through /run/wegc/broker.sock -> /proc/self/fd/5) and dies with the broker thread that started it (PR_SET_PDEATHSIG,
# as setpriv --pdeathsig KILL in broker/box.sh; setpriv is not in the runtime).
import ctypes, os, signal, sys
ctypes.CDLL(None, use_errno=True).prctl(1, signal.SIGKILL)  # PR_SET_PDEATHSIG
fd = os.open(sys.argv[1], os.O_PATH)
os.dup2(fd, 5, inheritable=True)
os.close(fd)
os.execvp(sys.argv[2], sys.argv[2:])
