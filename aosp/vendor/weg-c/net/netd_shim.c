/*
 * netd's client side for AOSP's net.c (android/multinetwork.h) and NetworkUtils: the host's networks as the broker
 * (probe.Connectivity) lists them in WEGC_NET/networks, one line each: "netId ifindex [dns server...]", first "default
 * netId" for the default network. Where netd marks a
 * socket with a network (fwmark), it is bound to that network's interface (SO_BINDTOIFINDEX; the kernel allows it without
 * CAP_NET_RAW on a socket not yet bound to one): in an app process by libwegcuid when it connects or sends, not to an address
 * of this machine (wegc_net_socket); a process's network (bindProcessToNetwork) the same for its sockets (wegc_net_process);
 * a resolver's network is kept. A query on a network with DNS servers goes to
 * them, from a socket bound to its interface, on a thread each, the answer through a socket pair as from netd: the caller
 * polls the descriptor and reads it with resNetworkResult. Without a network or without servers of its own (the kernel's
 * view knows them only for the default network) it goes to the host's resolver (glibc's res_send). Socket tags (traffic
 * statistics) are not kept. A network whose interface is not in this namespace (ifindex 0: a test's fake NetworkManager)
 * binds nothing and has the host's resolver.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <arpa/nameser.h>
#include <poll.h>
#include <pthread.h>
#include <resolv.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <unistd.h>
#include "netd/NetdClient.h"
#ifndef SO_BINDTOIFINDEX
#define SO_BINDTOIFINDEX 62
#endif
#define NETID_USE_LOCAL_NAMESERVERS 0x80000000u

/* a network of the broker's list: its interface and DNS servers; 0, or -ENONET if it is not there */
struct net { int32_t ifindex; int32_t ndns; struct sockaddr_storage dns[4]; };
static int32_t net_get(unsigned netId, struct net *n)
{
	const char *d = getenv("WEGC_NET");
	char path[4096], line[1024];
	if (d == NULL) return -ENONET;
	snprintf(path, sizeof path, "%s/networks", d);
	FILE *f = fopen(path, "re");
	if (f == NULL) return -ENONET;
	int32_t r = -ENONET;
	while (r != 0 && fgets(line, sizeof line, f) != NULL) {
		char *save = NULL, *t = strtok_r(line, " \n", &save);
		if (t == NULL || strtoul(t, NULL, 10) != netId || (t = strtok_r(NULL, " \n", &save)) == NULL) continue;
		memset(n, 0, sizeof *n);
		n->ifindex = (int32_t)strtol(t, NULL, 10);
		while ((t = strtok_r(NULL, " \n", &save)) != NULL && n->ndns < 4) {
			struct sockaddr_in *a4 = (struct sockaddr_in *)&n->dns[n->ndns];
			struct sockaddr_in6 *a6 = (struct sockaddr_in6 *)&n->dns[n->ndns];
			if (inet_pton(AF_INET, t, &a4->sin_addr) == 1) { a4->sin_family = AF_INET; a4->sin_port = htons(53); n->ndns++; }
			else if (inet_pton(AF_INET6, t, &a6->sin6_addr) == 1) { a6->sin6_family = AF_INET6; a6->sin6_port = htons(53); a6->sin6_scope_id = (uint32_t)n->ifindex; n->ndns++; }
		}
		r = 0;
	}
	fclose(f);
	return r;
}

/* a socket of a network: in an app process libwegcuid binds it to the interface when it connects or sends, except to an
 * address of this machine (loopback stays reachable as on Android); elsewhere it is bound now: already there is no change,
 * binding it anew needs CAP_NET_RAW */
static int32_t bind_if(int fd, int32_t ifindex)
{
	int32_t (*f)(int, int32_t) = (int32_t (*)(int, int32_t))dlsym(RTLD_DEFAULT, "wegc_net_socket");
	if (f != NULL && f(fd, ifindex) == 0) return 0;
	if (ifindex <= 0) return 0;
	int32_t cur = 0;
	socklen_t l = sizeof cur;
	if (getsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &cur, &l) == 0 && cur == ifindex) return 0;
	return setsockopt(fd, SOL_SOCKET, SO_BINDTOIFINDEX, &ifindex, sizeof ifindex);
}
int setNetworkForSocket(unsigned netId, int fd)
{
	struct net n = {0};
	int32_t r = netId == NETID_UNSET ? 0 : net_get(netId, &n);
	if (r != 0) return r;
	if (bind_if(fd, n.ifindex) != 0) return -errno;
	return 0;
}
#ifdef WEGC_NETD_OF_PROCESS
/* the build for bionic code (libwvndk): the process has one network choice, the one libwegc_netd keeps for Java's
 * NetworkUtils (bindProcessToNetwork) and the NDK alike */
static void *netd(const char *name) {
    static void *lib;
    if (!lib) lib = dlopen("libwegc_netd.so", RTLD_NOW);
    return lib ? dlsym(lib, name) : NULL;
}
int setNetworkForProcess(unsigned netId) { int (*f)(unsigned) = netd("setNetworkForProcess"); return f ? f(netId) : -ENOSYS; }
unsigned getNetworkForProcess(void) { unsigned (*f)(void) = netd("getNetworkForProcess"); return f ? f() : 0; }
int setNetworkForResolv(unsigned netId) { int (*f)(unsigned) = netd("setNetworkForResolv"); return f ? f(netId) : -ENOSYS; }
int getNetworkForDns(unsigned *netId) { int (*f)(unsigned *) = netd("getNetworkForDns"); if (f) return f(netId); *netId = 0; return 0; }
#else
static unsigned proc_net, dns_net;
int setNetworkForProcess(unsigned netId)
{
	struct net n = {0};
	int32_t r = netId == NETID_UNSET ? 0 : net_get(netId, &n);
	if (r != 0) return r;
	void (*f)(int32_t) = (void (*)(int32_t))dlsym(RTLD_DEFAULT, "wegc_net_process");   /* libwegcuid (LD_PRELOAD of apps) */
	if (f != NULL) f(n.ifindex);
	proc_net = netId;
	return 0;
}
unsigned getNetworkForProcess(void) { return proc_net; }
int setNetworkForResolv(unsigned netId) { dns_net = netId; return 0; }
/* netd's network for a query without one: the resolver's, else the process's, else the default network (the broker's
 * line "default netId"; NETID_UNSET without one) */
int getNetworkForDns(unsigned *netId)
{
	const char *d = getenv("WEGC_NET");
	char path[4096], line[64];
	*netId = dns_net ? dns_net : proc_net;
	if (*netId != NETID_UNSET || d == NULL) return 0;
	snprintf(path, sizeof path, "%s/networks", d);
	FILE *f = fopen(path, "re");
	if (f == NULL) return 0;
	if (fgets(line, sizeof line, f) != NULL && strncmp(line, "default ", 8) == 0) *netId = (unsigned)strtoul(line + 8, NULL, 10);
	fclose(f);
	return 0;
}
#endif

/* a query to the network's servers from sockets bound to its interface (UDP, as netd's resolver first does); the answer's
 * length, or -errno */
static int32_t net_send(const struct net *n, const uint8_t *msg, size_t len, uint8_t *answer, size_t anslen)
{
	int32_t r = -ETIMEDOUT;
	for (int32_t i = 0; i < n->ndns && r < 0; i++) {
		/* this network's, whatever the process's network is */
		int fd = (int)syscall(SYS_socket, n->dns[i].ss_family, SOCK_DGRAM | SOCK_CLOEXEC, 0);
		if (fd < 0) { r = -errno; continue; }
		socklen_t al = n->dns[i].ss_family == AF_INET ? sizeof(struct sockaddr_in) : sizeof(struct sockaddr_in6);
		if (bind_if(fd, n->ifindex) != 0
				|| connect(fd, (const struct sockaddr *)&n->dns[i], al) != 0 || send(fd, msg, len, 0) != (ssize_t)len) {
			r = -errno; close(fd); continue;
		}
		struct pollfd p = {fd, POLLIN, 0};
		while (poll(&p, 1, 5000) == 1) {
			ssize_t k = recv(fd, answer, anslen, 0);
			if (k >= 2 && len >= 2 && memcmp(answer, msg, 2) == 0) { r = (int32_t)k; break; }   /* its id */
			if (k < 0) { r = -errno; break; }
		}
		close(fd);
	}
	return r;
}
/* the network of a query: the given one, else the resolver's or process's; 1 with its servers, 0 for the host's resolver */
static int32_t net_of_query(unsigned netId, struct net *n)
{
	netId &= ~NETID_USE_LOCAL_NAMESERVERS;
	if (netId == NETID_UNSET) getNetworkForDns(&netId);
	if (netId == NETID_UNSET) return 0;
	int32_t r = net_get(netId, n);
	return r != 0 ? r : n->ndns > 0 && n->ifindex > 0;
}

static int32_t name_end(const uint8_t *a, int32_t len, int32_t off);
/* netd's check of a query (DnsProxyListener parseQuery, on ns_initparse): a header, a question, every record its counts
 * name inside the message */
static int32_t query_ok(const uint8_t *m, int32_t len)
{
	if (len < 12 || (m[4] << 8 | m[5]) == 0) return 0;
	int32_t off = 12;
	for (int32_t s = 0; s < 4; s++)
		for (int32_t i = 0, c = m[4 + 2 * s] << 8 | m[5 + 2 * s]; i < c; i++) {
			if ((off = name_end(m, len, off)) < 0 || (off += s == 0 ? 4 : 10) > len) return 0;
			if (s > 0 && (off += m[off - 2] << 8 | m[off - 1]) > len) return 0;
		}
	return 1;
}
struct query { int fd; int32_t on, err; struct net n; size_t len; uint8_t msg[]; };
static void *send_query(void *a)
{
	struct query *q = a;
	uint8_t answer[8192];
	int32_t n = q->err ? q->err : q->on ? net_send(&q->n, q->msg, q->len, answer, sizeof answer) : res_send(q->msg, (int)q->len, answer, sizeof answer);
	int32_t head[2] = {n < 0 ? -1 : answer[3] & 0xf, n < 0 ? (q->on || q->err ? n : -ETIMEDOUT) : n};
	struct iovec io[2] = {{head, sizeof head}, {answer, n > 0 ? (size_t)n : 0}};
	struct msghdr m = {.msg_iov = io, .msg_iovlen = 2};
	sendmsg(q->fd, &m, MSG_NOSIGNAL);
	close(q->fd);
	free(q);
	return NULL;
}
int resNetworkSend(unsigned netId, const uint8_t *msg, size_t len, uint32_t flags)
{
	int sv[2];
	pthread_t t;
	char cmd[64];
	/* netd's client sends "resnsend NETID FLAGS BASE64\0" as one command of at most 4096 bytes */
	if ((size_t)snprintf(cmd, sizeof cmd, "resnsend %u %u ", netId, flags) + (len + 2) / 3 * 4 + 1 > 4096) return -EMSGSIZE;
	struct query *q = malloc(sizeof *q + len);
	if (!q) return -ENOMEM;
	q->on = net_of_query(netId, &q->n);
	if (q->on < 0) { int32_t r = q->on; free(q); return r; }
	q->err = query_ok(msg, (int32_t)len) ? 0 : -EINVAL;   /* netd answers an invalid one with EINVAL */
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) { free(q); return -errno; }
	q->fd = sv[1]; q->len = len;
	memcpy(q->msg, msg, len);
	if (pthread_create(&t, NULL, send_query, q) != 0) { close(sv[0]); close(sv[1]); free(q); return -EAGAIN; }
	pthread_detach(t);
	return sv[0];
}

/* the offset after a name in a DNS message (labels, or a compression pointer), -1 past its end */
static int32_t name_end(const uint8_t *a, int32_t len, int32_t off)
{
	while (off >= 0 && off < len) {
		if (a[off] == 0) return off + 1;
		if ((a[off] & 0xc0) == 0xc0) return off + 2 <= len ? off + 2 : -1;
		off += 1 + a[off];
	}
	return -1;
}

/* android_getaddrinfofornet of libcore (and of net.c, host_resolv.c): on a network with servers of its own, its A and AAAA
 * records from them, each address an addrinfo as glibc makes it (numeric, so the caller frees the list with freeaddrinfo);
 * else the host's resolver */
int wegc_getaddrinfofornet(const char *node, const char *service, const struct addrinfo *hints, unsigned netid, struct addrinfo **res)
{
	struct net n;
	struct addrinfo h = hints ? *hints : (struct addrinfo){.ai_family = AF_UNSPEC};
	int32_t on = node != NULL ? net_of_query(netid, &n) : 0;
	if (on < 0) return EAI_FAIL;
	if (on == 0 || (h.ai_flags & AI_NUMERICHOST)) return getaddrinfo(node, service, hints, res);
	h.ai_flags |= AI_NUMERICHOST;
	if (getaddrinfo(node, service, &h, res) == 0) return 0;   /* a numeric address */
	struct addrinfo *first = NULL, **tail = &first;
	int32_t err = EAI_NONAME;
	for (int32_t k = 0; k < 2; k++) {
		int32_t type = k == 0 ? ns_t_aaaa : ns_t_a, fam = k == 0 ? AF_INET6 : AF_INET;
		if (h.ai_family != AF_UNSPEC && h.ai_family != fam) continue;
		uint8_t q[NS_PACKETSZ], a[8192];
		int32_t ql = res_mkquery(ns_o_query, node, ns_c_in, type, NULL, 0, NULL, q, sizeof q), al;
		if (ql < 0) return EAI_FAIL;
		if ((al = net_send(&n, q, (size_t)ql, a, sizeof a)) < 0) { err = EAI_AGAIN; continue; }
		/* the answer section (header, the question skipped); parsed here: glibc's ns_* parser is in libresolv,
		 * which is not loaded into every app */
		int32_t an = al >= 12 ? (a[6] << 8 | a[7]) : 0, off = al >= 12 && (a[4] << 8 | a[5]) == 1 ? name_end(a, al, 12) : -1;
		if (off < 0 || (off += 4) > al) { err = EAI_FAIL; continue; }
		for (int32_t i = 0; i < an && (off = name_end(a, al, off)) >= 0 && off + 10 <= al; i++) {
			int32_t t = a[off] << 8 | a[off + 1], len = a[off + 8] << 8 | a[off + 9];
			char text[INET6_ADDRSTRLEN];
			struct addrinfo *one;
			off += 10;
			if (off + len > al) break;
			if (t == type && len == (k == 0 ? 16 : 4) && inet_ntop(fam, a + off, text, sizeof text) != NULL
					&& getaddrinfo(text, service, &h, &one) == 0) {
				*tail = one;
				while (*tail) tail = &(*tail)->ai_next;
			}
			off += len;
		}
	}
	*res = first;
	return first ? 0 : err;
}

int resNetworkQuery(unsigned netId, const char *dname, int ns_class, int ns_type, uint32_t flags)
{
	uint8_t msg[NS_PACKETSZ];
	int n = res_mkquery(ns_o_query, dname, ns_class, ns_type, NULL, 0, NULL, msg, sizeof msg);
	return n < 0 ? -EMSGSIZE : resNetworkSend(netId, msg, (size_t)n, flags);   /* netd: a name its query cannot hold (label > 63, name > 255) */
}
int resNetworkResult(int fd, int *rcode, uint8_t *answer, size_t anslen)
{
	int32_t head[2];
	uint8_t buf[sizeof head + 8192];
	ssize_t n = recv(fd, buf, sizeof buf, 0);
	close(fd);
	if (n < (ssize_t)sizeof head) return -EBADMSG;
	memcpy(head, buf, sizeof head);
	if (head[1] < 0) return head[1];
	if ((size_t)head[1] > anslen) return -EMSGSIZE;
	*rcode = head[0];
	memcpy(answer, buf + sizeof head, (size_t)head[1]);
	return head[1];
}
void resNetworkCancel(int fd) { close(fd); }
int tagSocket(int fd, uint32_t tag, uid_t uid) { (void)fd; (void)tag; (void)uid; return 0; }
int untagSocket(int fd) { (void)fd; return 0; }
