#include "pdn_rt.h"

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "wasm_export.h"

#define PDN_WASM_STACK_SIZE (64 * 1024)
/*
 * No host-managed WASM app heap: pdn.wasm has its own bump allocator and
 * inserts its heap into the linear memory when it grows. A WAMR app heap
 * occupies the first page after the initial 4 MiB and its allocator metadata
 * collides with the engine's scratch buffers on long windows once allocation
 * passes 4 MiB (AOT builds showed corrupted audio and out-of-bounds traps).
 * Zero heap size leaves the whole linear memory to pdn.wasm.
 */
#define PDN_WASM_HEAP_SIZE  (0)
#define PDN_EXEC_STACK_SIZE (64 * 1024)
/* Sanity cap for a single window: 10 minutes of 24 kHz audio. */
#define PDN_MAX_WINDOW_SAMPLES (24000 * 600)
#define PDN_FIRST_CHUNK 16
#define PDN_NEXT_CHUNK 40

enum PdnFnId {
    FN_NOISE_MODE = 0,
    FN_TEXT,
    FN_DECODE,
    FN_DEC_BEGIN,
    FN_DEC_STEP,
    FN_WAVE,
    FN_ALLOC,
    FN_INIT_OPT,
    FN_INIT,
    FN_MISSING,
    FN_SET_INT8_MASK,
    FN_COUNT
};

static const char *const kFnNames[FN_COUNT] = {
    "pdn_noise_mode",
    "pdn_text",
    "pdn_decode",
    "pdn_dec_begin",
    "pdn_dec_step",
    "pdn_wave",
    "pdn_alloc",
    "pdn_init_opt",
    "pdn_init",
    "pdn_missing",
    "pdn_set_int8_mask",
};

struct PdnInstance {
    wasm_module_t module;
    wasm_module_inst_t inst;
    wasm_exec_env_t exec_env;
    uint8_t *aot_buf;
    uint32_t aot_len;
    /* Cached wasm function handles (hot exports are resolved once). */
    wasm_function_inst_t funcs[FN_COUNT];
    /* Seed for pdn_noise_mode(0, seed++), one sequence per instance. */
    uint32_t seed;
};

static pthread_once_t g_init_once = PTHREAD_ONCE_INIT;
static int g_init_ok = 0;

static void runtime_init_once(void) {
    RuntimeInitArgs args;
    memset(&args, 0, sizeof(args));
    args.mem_alloc_type = Alloc_With_System_Allocator;
    /*
     * WAMR 2.4.3 picks AOT from the module's magic ("\0aot") and this
     * runtime is built AOT-only (WAMR_BUILD_INTERP=0, WAMR_BUILD_AOT=1),
     * so no interpreter is compiled in and Mode_Default is correct.
     */
    args.running_mode = (RunningMode)0; /* Mode_Default (internal to WAMR) */
    g_init_ok = wasm_runtime_full_init(&args) ? 1 : 0;
    if (g_init_ok) {
        wasm_runtime_set_log_level(WASM_LOG_LEVEL_FATAL);
    }
}

static bool ensure_runtime(char *err, size_t err_len) {
    pthread_once(&g_init_once, runtime_init_once);
    if (!g_init_ok) {
        snprintf(err, err_len, "wasm_runtime_full_init failed");
        return false;
    }
    if (!wasm_runtime_thread_env_inited()) {
        if (!wasm_runtime_init_thread_env()) {
            snprintf(err, err_len, "wasm_runtime_init_thread_env failed");
            return false;
        }
    }
    return true;
}

static void copy_err(char *err, size_t err_len, const char *msg) {
    if (err && err_len) {
        snprintf(err, err_len, "%s", msg ? msg : "unknown error");
    }
}

static void capture_exception(wasm_module_inst_t inst, char *err,
                              size_t err_len, const char *prefix) {
    char ex[256];
    ex[0] = '\0';
    const char *msg = wasm_runtime_get_exception(inst);
    if (msg) {
        snprintf(ex, sizeof(ex), "%s", msg);
        wasm_runtime_clear_exception(inst);
    }
    if (ex[0]) {
        snprintf(err, err_len, "%s: %s", prefix, ex);
    } else {
        snprintf(err, err_len, "%s", prefix);
    }
}

static wasm_function_inst_t fn_by_id(PdnInstance *p, enum PdnFnId id) {
    if (!p || id < 0 || id >= FN_COUNT) {
        return NULL;
    }
    if (!p->funcs[id]) {
        p->funcs[id] = wasm_runtime_lookup_function(p->inst, kFnNames[id]);
    }
    return p->funcs[id];
}

PdnInstance *pdn_rt_create(const uint8_t *aot, uint32_t aot_len,
                           char *err, size_t err_len) {
    if (!ensure_runtime(err, err_len)) {
        return NULL;
    }
    if (!aot || aot_len < 8) {
        copy_err(err, err_len, "empty aot module");
        return NULL;
    }
    uint8_t *buf = (uint8_t *)malloc(aot_len);
    if (!buf) {
        copy_err(err, err_len, "out of memory copying aot");
        return NULL;
    }
    memcpy(buf, aot, aot_len);
    char wamr_err[256];
    wamr_err[0] = '\0';
    wasm_module_t module = wasm_runtime_load(buf, aot_len, wamr_err,
                                             sizeof(wamr_err));
    if (!module) {
        snprintf(err, err_len, "wasm_runtime_load failed: %s", wamr_err);
        free(buf);
        return NULL;
    }
    wamr_err[0] = '\0';
    wasm_module_inst_t inst = wasm_runtime_instantiate(module, PDN_WASM_STACK_SIZE,
                                                       PDN_WASM_HEAP_SIZE,
                                                       wamr_err, sizeof(wamr_err));
    if (!inst) {
        snprintf(err, err_len, "wasm_runtime_instantiate failed: %s", wamr_err);
        wasm_runtime_unload(module);
        free(buf);
        return NULL;
    }
    PdnInstance *p = (PdnInstance *)calloc(1, sizeof(PdnInstance));
    if (!p) {
        wasm_runtime_deinstantiate(inst);
        wasm_runtime_unload(module);
        free(buf);
        copy_err(err, err_len, "out of memory allocating instance");
        return NULL;
    }
    p->module = module;
    p->inst = inst;
    p->aot_buf = buf;
    p->aot_len = aot_len;
    p->seed = 1;
    /* One reusable execution environment per instance. */
    p->exec_env = wasm_runtime_create_exec_env(inst, PDN_EXEC_STACK_SIZE);
    if (!p->exec_env) {
        pdn_rt_destroy(p);
        copy_err(err, err_len, "wasm_runtime_create_exec_env failed");
        return NULL;
    }
    return p;
}

void pdn_rt_destroy(PdnInstance *p) {
    if (!p) return;
    if (p->exec_env) wasm_runtime_destroy_exec_env(p->exec_env);
    if (p->inst) wasm_runtime_deinstantiate(p->inst);
    if (p->module) wasm_runtime_unload(p->module);
    free(p->aot_buf);
    free(p);
}

bool pdn_rt_has_function(PdnInstance *p, const char *name) {
    if (!p || !name) return false;
    for (int i = 0; i < FN_COUNT; i++) {
        if (strcmp(name, kFnNames[i]) == 0) {
            return fn_by_id(p, (enum PdnFnId)i) != NULL;
        }
    }
    return wasm_runtime_lookup_function(p->inst, name) != NULL;
}

/* Calls a cached function handle with up to 16 uint32 arguments. */
static bool call_fn(PdnInstance *p, wasm_function_inst_t func,
                    const uint32_t *args, uint32_t argc, int32_t *ret,
                    char *err, size_t err_len, const char *name) {
    if (ret) *ret = 0;
    if (!p || !p->exec_env) {
        copy_err(err, err_len, "invalid instance");
        return false;
    }
    if (!func) {
        snprintf(err, err_len, "missing wasm export: %s", name ? name : "?");
        return false;
    }
    if (argc > 16) {
        snprintf(err, err_len, "too many arguments for %s",
                 name ? name : "call");
        return false;
    }
    uint32_t argv[17];
    memset(argv, 0, sizeof(argv));
    for (uint32_t i = 0; i < argc; i++) {
        argv[i] = args[i];
    }
    if (!wasm_runtime_call_wasm(p->exec_env, func, argc, argv)) {
        capture_exception(p->inst, err, err_len, name ? name : "wasm call");
        return false;
    }
    if (ret) *ret = (int32_t)argv[0];
    return true;
}

static bool lookup_known_name(const char *name, enum PdnFnId *out) {
    for (int i = 0; i < FN_COUNT; i++) {
        if (strcmp(name, kFnNames[i]) == 0) {
            *out = (enum PdnFnId)i;
            return true;
        }
    }
    return false;
}

bool pdn_rt_call(PdnInstance *p, const char *name, const int32_t *args,
                 uint32_t argc, int32_t *ret, char *err, size_t err_len) {
    if (ret) *ret = 0;
    if (!p || !name) {
        copy_err(err, err_len, "invalid call");
        return false;
    }
    if (!ensure_runtime(err, err_len)) {
        return false;
    }
    wasm_function_inst_t func;
    enum PdnFnId id;
    if (lookup_known_name(name, &id)) {
        func = fn_by_id(p, id);
    } else {
        func = wasm_runtime_lookup_function(p->inst, name);
    }
    if (!func) {
        snprintf(err, err_len, "missing wasm export: %s", name);
        return false;
    }
    if (argc > 16) {
        snprintf(err, err_len, "too many arguments for %s", name);
        return false;
    }
    uint32_t argv[16];
    for (uint32_t i = 0; i < argc; i++) {
        argv[i] = (uint32_t)args[i];
    }
    return call_fn(p, func, argv, argc, ret, err, err_len, name);
}

void *pdn_rt_check_range(PdnInstance *p, uint32_t ptr, uint32_t len,
                         char *err, size_t err_len) {
    if (!p || !p->inst) {
        copy_err(err, err_len, "invalid instance");
        return NULL;
    }
    if (len == 0) return NULL;
    if (!wasm_runtime_validate_app_addr(p->inst, (uint64_t)ptr, (uint64_t)len)) {
        capture_exception(p->inst, err, err_len, "invalid wasm memory range");
        return NULL;
    }
    void *native = wasm_runtime_addr_app_to_native(p->inst, (uint64_t)ptr);
    if (!native) {
        copy_err(err, err_len, "invalid wasm memory pointer");
    }
    return native;
}

bool pdn_rt_write(PdnInstance *p, uint32_t ptr, const void *src, uint32_t len,
                  char *err, size_t err_len) {
    if (len == 0) return true;
    if (!src) {
        copy_err(err, err_len, "null source buffer");
        return false;
    }
    void *dst = pdn_rt_check_range(p, ptr, len, err, err_len);
    if (!dst) return false;
    memcpy(dst, src, len);
    return true;
}

bool pdn_rt_read(PdnInstance *p, uint32_t ptr, void *dst, uint32_t len,
                 char *err, size_t err_len) {
    if (len == 0) return true;
    if (!dst) {
        copy_err(err, err_len, "null destination buffer");
        return false;
    }
    void *src = pdn_rt_check_range(p, ptr, len, err, err_len);
    if (!src) return false;
    memcpy(dst, src, len);
    return true;
}

bool pdn_rt_read_cstr(PdnInstance *p, uint32_t ptr, char *dst, uint32_t maxlen,
                      char *err, size_t err_len) {
    if (!dst || maxlen == 0) return false;
    dst[0] = '\0';
    if (!p || !p->inst) {
        copy_err(err, err_len, "invalid instance");
        return false;
    }
    if (!wasm_runtime_validate_app_str_addr(p->inst, (uint64_t)ptr)) {
        capture_exception(p->inst, err, err_len, "invalid wasm string address");
        return false;
    }
    const char *src = (const char *)wasm_runtime_addr_app_to_native(p->inst, (uint64_t)ptr);
    if (!src) {
        copy_err(err, err_len, "invalid wasm string pointer");
        return false;
    }
    size_t n = strnlen(src, maxlen - 1);
    memcpy(dst, src, n);
    dst[n] = '\0';
    return true;
}

bool pdn_rt_synth_window(PdnInstance *p, uint32_t ids_ptr, const int32_t *ids,
                         uint32_t nids, float speed, bool single_shot,
                         float **wave_out, uint32_t *samples_out,
                         char *err, size_t err_len) {
    if (wave_out) *wave_out = NULL;
    if (samples_out) *samples_out = 0;
    if (!p || !p->exec_env || !ids || nids == 0 || nids > 512) {
        copy_err(err, err_len, "invalid synthesis arguments");
        return false;
    }
    if (!ensure_runtime(err, err_len)) {
        return false;
    }
    /* Write ids straight into wasm linear memory. */
    uint32_t id_bytes = nids * 4;
    void *id_dst = pdn_rt_check_range(p, ids_ptr, id_bytes, err, err_len);
    if (!id_dst) {
        return false;
    }
    memcpy(id_dst, ids, id_bytes);

    /* Resolve all hot handles once; fail clearly if the AOT is mismatched. */
    wasm_function_inst_t f_noise = fn_by_id(p, FN_NOISE_MODE);
    wasm_function_inst_t f_text = fn_by_id(p, FN_TEXT);
    wasm_function_inst_t f_wave = fn_by_id(p, FN_WAVE);
    wasm_function_inst_t f_body = fn_by_id(p, single_shot ? FN_DECODE : FN_DEC_BEGIN);
    if (!f_noise || !f_text || !f_wave || !f_body) {
        copy_err(err, err_len, "pdn.aot is missing a required export (not the pdn v3 engine)");
        return false;
    }

    int32_t ret = 0;
    uint32_t seed = p->seed++;
    uint32_t a[16];
    a[0] = 0; /* stochastic noise mode, matches pdn.mjs stream/synth */
    a[1] = seed;
    if (!call_fn(p, f_noise, a, 2, &ret, err, err_len, kFnNames[FN_NOISE_MODE])) {
        return false;
    }
    uint32_t speed_bits;
    memcpy(&speed_bits, &speed, sizeof(speed_bits));
    a[0] = ids_ptr;
    a[1] = nids;
    a[2] = speed_bits;
    if (!call_fn(p, f_text, a, 3, &ret, err, err_len, kFnNames[FN_TEXT])) {
        return false;
    }
    uint32_t samples = 0;
    if (single_shot) {
        if (!call_fn(p, f_body, NULL, 0, &ret, err, err_len, kFnNames[FN_DECODE])) {
            return false;
        }
        if (ret < 0) {
            snprintf(err, err_len, "pdn_decode returned %d", ret);
            return false;
        }
        samples = (uint32_t)ret;
    } else {
        if (!call_fn(p, f_body, NULL, 0, &ret, err, err_len, kFnNames[FN_DEC_BEGIN])) {
            return false;
        }
        if (ret < 0) {
            snprintf(err, err_len, "pdn_dec_begin returned %d", ret);
            return false;
        }
        samples = (uint32_t)ret;
    }
    if (samples > PDN_MAX_WINDOW_SAMPLES) {
        snprintf(err, err_len, "waveform too long: %u samples", samples);
        return false;
    }
    if (samples == 0) {
        return true;
    }
    if (!single_shot) {
        wasm_function_inst_t f_step = fn_by_id(p, FN_DEC_STEP);
        if (!f_step) {
            copy_err(err, err_len, "missing wasm export: pdn_dec_step");
            return false;
        }
        uint32_t done = 0;
        uint32_t chunk = PDN_FIRST_CHUNK;
        uint32_t guard = 0;
        while (done < samples) {
            if (++guard > samples + 1024) {
                copy_err(err, err_len, "pdn_dec_step did not converge");
                return false;
            }
            a[0] = chunk;
            if (!call_fn(p, f_step, a, 1, &ret, err, err_len, kFnNames[FN_DEC_STEP])) {
                return false;
            }
            chunk = PDN_NEXT_CHUNK;
            if (ret < 0 || (uint32_t)ret < done) {
                snprintf(err, err_len, "pdn_dec_step went backwards: %d < %u", ret, done);
                return false;
            }
            if ((uint32_t)ret > samples) {
                snprintf(err, err_len, "pdn_dec_step overran buffer: %d > %u", ret, samples);
                return false;
            }
            done = (uint32_t)ret;
        }
    }
    if (!call_fn(p, f_wave, NULL, 0, &ret, err, err_len, kFnNames[FN_WAVE])) {
        return false;
    }
    if (ret <= 0) {
        snprintf(err, err_len, "pdn_wave returned %d", ret);
        return false;
    }
    uint32_t wave_ptr = (uint32_t)ret;
    uint64_t wave_bytes = (uint64_t)samples * 4u;
    if (wave_bytes > 0xFFFFFFFFull) {
        copy_err(err, err_len, "waveform too large");
        return false;
    }
    void *wave = pdn_rt_check_range(p, wave_ptr, (uint32_t)wave_bytes, err, err_len);
    if (!wave) {
        return false;
    }
    if (wave_out) *wave_out = (float *)wave;
    if (samples_out) *samples_out = samples;
    return true;
}
