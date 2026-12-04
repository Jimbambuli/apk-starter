"""Test tool of net2.sh, in its router namespace: an mDNS responder on one interface (argv: INTERFACE ADDRESS NAME) that
answers a query for _wegctest._tcp.local with the service NAME (PTR, SRV port 7000, TXT, A of ADDRESS), as a device in
that network would."""
import socket, struct, sys

ifname, addr, name = sys.argv[1:4]
TYPE = '_wegctest._tcp.local'
INST = name + '.' + TYPE
HOST = name + '.local'

def enc(n):
    return b''.join(bytes([len(p)]) + p.encode() for p in n.split('.')) + b'\0'

def rr(n, t, data, cls=1, ttl=120):
    return enc(n) + struct.pack('>HHIH', t, cls, ttl, len(data)) + data

def answer():
    an = [rr(TYPE, 12, enc(INST))]
    ad = [rr(INST, 33, struct.pack('>HHH', 0, 0, 7000) + enc(HOST), 0x8001), rr(INST, 16, b'\x07who=far', 0x8001),
          rr(HOST, 1, socket.inet_aton(addr), 0x8001)]
    return struct.pack('>HHHHHH', 0, 0x8400, 0, len(an), 0, len(ad)) + b''.join(an) + b''.join(ad)

def qnames(m):
    n, i, out = struct.unpack('>H', m[4:6])[0], 12, []
    for _ in range(n):
        labels = []
        while m[i]:
            if m[i] >= 0xc0: i += 1; break
            labels.append(m[i + 1:i + 1 + m[i]].decode(errors='replace')); i += 1 + m[i]
        i += 5
        out.append('.'.join(labels).lower())
    return out

s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
s.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, ifname.encode())
s.bind(('', 5353))
s.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, socket.inet_aton('224.0.0.251') + socket.inet_aton(addr))
s.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(addr))
print('mdns serving', ifname, addr, name, flush=True)
while True:
    m, peer = s.recvfrom(9000)
    if struct.unpack('>H', m[2:4])[0] & 0x8000: continue   # a response
    q = qnames(m)
    print('mdns query', q, 'from', peer[0], flush=True)
    if TYPE.lower() in q or INST.lower() in q or HOST.lower() in q:
        s.sendto(answer(), ('224.0.0.251', 5353))
