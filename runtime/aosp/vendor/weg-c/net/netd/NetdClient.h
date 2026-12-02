/* What frameworks/base/native/android/net.c (AOSP, unchanged) calls of netd's client library: here netd_shim.c */
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>
#define NETID_UNSET 0u
int setNetworkForSocket(unsigned netId, int socketFd);
int setNetworkForProcess(unsigned netId);
unsigned getNetworkForProcess(void);
int setNetworkForResolv(unsigned netId);
int getNetworkForDns(unsigned *dnsNetId);
int resNetworkQuery(unsigned netId, const char *dname, int ns_class, int ns_type, uint32_t flags);
int resNetworkSend(unsigned netId, const uint8_t *msg, size_t msglen, uint32_t flags);
int resNetworkResult(int fd, int *rcode, uint8_t *answer, size_t anslen);
void resNetworkCancel(int fd);
int tagSocket(int socketFd, uint32_t tag, uid_t uid);
int untagSocket(int socketFd);
