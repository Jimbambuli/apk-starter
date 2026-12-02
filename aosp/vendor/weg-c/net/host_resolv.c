/* android_getaddrinfofornet for net.c in the host libraries: glibc's resolver (glibc's struct addrinfo; the caller is host code) */
#include "netd/resolv_netid.h"

int android_getaddrinfofornet(const char *node, const char *service, const struct addrinfo *hints, unsigned netid, unsigned mark, struct addrinfo **res)
{
	(void)netid; (void)mark;
	return getaddrinfo(node, service, hints, res);
}
