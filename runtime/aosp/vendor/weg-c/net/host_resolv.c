/* android_getaddrinfofornet for net.c in the host libraries: the netd client's lookup on a network (netd_shim.c; glibc's struct
 * addrinfo, the caller is host code) */
#include "netd/resolv_netid.h"

int wegc_getaddrinfofornet(const char *node, const char *service, const struct addrinfo *hints, unsigned netid, struct addrinfo **res);
int android_getaddrinfofornet(const char *node, const char *service, const struct addrinfo *hints, unsigned netid, unsigned mark, struct addrinfo **res)
{
	(void)mark;
	return wegc_getaddrinfofornet(node, service, hints, netid, res);
}
