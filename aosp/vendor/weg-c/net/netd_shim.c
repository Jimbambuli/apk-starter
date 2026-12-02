/*
 * netd's client side for AOSP's net.c (android/multinetwork.h): one network here, the host's, whatever its id. A process's or
 * its resolver's chosen network is kept; sockets need not be bound. DNS queries go to the host's resolver (glibc's res_send) on a
 * thread each, the answer through a socket pair as from netd: the caller polls the descriptor and reads it with resNetworkResult.
 * Socket tags (traffic statistics) are not kept.
 */
#include <errno.h>
#include <netdb.h>
#include <netinet/in.h>
#include <arpa/nameser.h>
#include <pthread.h>
#include <resolv.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
#include "netd/NetdClient.h"

int setNetworkForSocket(unsigned netId, int fd) { (void)netId; (void)fd; return 0; }
#ifdef WEGC_NETD_OF_PROCESS
/* the build for bionic code (libwvndk): the process has one network choice, the one libwegc_netd keeps for Java's
 * NetworkUtils (bindProcessToNetwork) and the NDK alike */
#include <dlfcn.h>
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
int setNetworkForProcess(unsigned netId) { proc_net = netId; return 0; }
unsigned getNetworkForProcess(void) { return proc_net; }
int setNetworkForResolv(unsigned netId) { dns_net = netId; return 0; }
int getNetworkForDns(unsigned *netId) { *netId = dns_net ? dns_net : proc_net; return 0; }
#endif

struct query { int fd; size_t len; uint8_t msg[]; };
static void *send_query(void *a)
{
	struct query *q = a;
	uint8_t answer[8192];
	int32_t n = res_send(q->msg, (int)q->len, answer, sizeof answer), head[2] = {n < 0 ? -1 : answer[3] & 0xf, n < 0 ? -ETIMEDOUT : n};
	struct iovec io[2] = {{head, sizeof head}, {answer, n > 0 ? (size_t)n : 0}};
	struct msghdr m = {.msg_iov = io, .msg_iovlen = 2};
	sendmsg(q->fd, &m, MSG_NOSIGNAL);
	close(q->fd);
	free(q);
	return NULL;
}
int resNetworkSend(unsigned netId, const uint8_t *msg, size_t len, uint32_t flags)
{
	(void)netId; (void)flags;
	int sv[2];
	pthread_t t;
	struct query *q = malloc(sizeof *q + len);
	if (!q) return -ENOMEM;
	if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, sv) != 0) { free(q); return -errno; }
	q->fd = sv[1]; q->len = len;
	memcpy(q->msg, msg, len);
	if (pthread_create(&t, NULL, send_query, q) != 0) { close(sv[0]); close(sv[1]); free(q); return -EAGAIN; }
	pthread_detach(t);
	return sv[0];
}
int resNetworkQuery(unsigned netId, const char *dname, int ns_class, int ns_type, uint32_t flags)
{
	uint8_t msg[NS_PACKETSZ];
	int n = res_mkquery(ns_o_query, dname, ns_class, ns_type, NULL, 0, NULL, msg, sizeof msg);
	return n < 0 ? -EINVAL : resNetworkSend(netId, msg, (size_t)n, flags);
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
