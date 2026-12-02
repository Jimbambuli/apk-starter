/* android_getaddrinfofornet of bionic's resolver, for net.c: here netd_shim.c */
#pragma once
#include <netdb.h>
int android_getaddrinfofornet(const char *node, const char *service, const struct addrinfo *hints, unsigned netid, unsigned mark, struct addrinfo **res);
