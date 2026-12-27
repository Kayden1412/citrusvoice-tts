/* Minimal bionic compatibility shim for the musl-built PDN runtime. */
extern int *__errno(void);
int *__errno_location(void) { return __errno(); }
