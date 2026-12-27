#ifndef PDN_RT_H
#define PDN_RT_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct PdnInstance PdnInstance;

/* Loads a WAMR AOT module (e.g. pdn.aot). The runtime is AOT-only. */
PdnInstance *pdn_rt_create(const uint8_t *aot, uint32_t aot_len,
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

/*
 * Runs one synthesis window end to end inside the cached execution
 * environment: pdn_noise_mode(0, seed++), pdn_text(ids, speed), then either
 * pdn_decode() or pdn_dec_begin()/pdn_dec_step(16, 40, 40, ...), and returns
 * a pointer to the waveform inside wasm linear memory (valid until the next
 * call into this instance).
 */
bool pdn_rt_synth_window(PdnInstance *p, uint32_t ids_ptr, const int32_t *ids,
                         uint32_t nids, float speed, bool single_shot,
                         float **wave_out, uint32_t *samples_out,
                         char *err, size_t err_len);

/* Direct pointer + length validation helper for JNI bulk transfers. */
void *pdn_rt_check_range(PdnInstance *p, uint32_t ptr, uint32_t len,
                         char *err, size_t err_len);

#ifdef __cplusplus
}
#endif

#endif
