#ifndef PDN_RT_H
#define PDN_RT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct PdnInstance PdnInstance;

PdnInstance *pdn_rt_create(const uint8_t *wasm, uint32_t wasm_len,
                           char *err, size_t err_len);
void pdn_rt_destroy(PdnInstance *p);
bool pdn_rt_has_function(PdnInstance *p, const char *name);
bool pdn_rt_call(PdnInstance *p, const char *name, const int32_t *args,
                 uint32_t argc, int32_t *ret, char *err, size_t err_len);
bool pdn_rt_write(PdnInstance *p, uint32_t ptr, const void *src, uint32_t len,
                  char *err, size_t err_len);
bool pdn_rt_read(PdnInstance *p, uint32_t ptr, void *dst, uint32_t len,
                 char *err, size_t err_len);
bool pdn_rt_read_cstr(PdnInstance *p, uint32_t ptr, char *dst, uint32_t maxlen,
                      char *err, size_t err_len);

#ifdef __cplusplus
}
#endif

#endif
