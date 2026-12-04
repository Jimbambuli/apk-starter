"""Test tool of net2.sh, in its router namespace: a web server on port 7000 of every address that answers with the
client's address (which network a connection came over), and a DNS server on each network's resolver address (argv:
ADDRESS=ANSWER ...) that gives who.test the ANSWER of that network and nothing else."""
import http.server, socket, socketserver, struct, sys, threading

class Who(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        b = self.client_address[0].encode()
        self.send_response(200); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
    def log_message(self, *a): pass

def dns(addr, answer):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.bind((addr, 53))
    while True:
        q, peer = s.recvfrom(512)
        i = 12; labels = []
        while q[i]: labels.append(q[i + 1:i + 1 + q[i]].decode()); i += 1 + q[i]
        qtype = struct.unpack('>H', q[i + 1:i + 3])[0]; question = q[12:i + 5]
        name = '.'.join(labels).lower(); ok = name == 'who.test'
        print('dns', addr, name, qtype, 'from', peer[0], flush=True)
        an = b'\xc0\x0c' + struct.pack('>HHIH', 1, 1, 60, 4) + socket.inet_aton(answer) if ok and qtype == 1 else b''
        flags = 0x8180 if ok else 0x8183   # response, recursion; NXDOMAIN for any other name
        s.sendto(q[:2] + struct.pack('>HHHHH', flags, 1, 1 if an else 0, 0, 0) + question + an, peer)

for arg in sys.argv[1:]:
    a, b = arg.split('=')
    threading.Thread(target=dns, args=(a, b), daemon=True).start()
socketserver.ThreadingTCPServer.allow_reuse_address = True
print('serving', flush=True)
socketserver.ThreadingTCPServer(('0.0.0.0', 7000), Who).serve_forever()
