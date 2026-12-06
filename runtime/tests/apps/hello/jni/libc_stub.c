/* Link-time stand-in for bionic's libc.so (as the NDK's stub libraries): soname libc.so, symbols versioned LIBC. */
int snprintf(char *b, unsigned long n, const char *f, ...) { (void)b; (void)n; (void)f; return 0; }
