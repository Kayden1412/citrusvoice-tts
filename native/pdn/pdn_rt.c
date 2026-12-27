#include "pdn_rt.h"

#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "wasm_export.h"

#define PDN_WASM_STACK_SIZE (64 * 1024)
#define PDN_WASM_HEAP_SIZE  (16 * 1024)
#define PDN_EXEC_STACK_SIZE (64 * 1024)

struct PdnInstance {
    wasm_module_t module;
    wasm_module_inst_t inst;
    uint8_t *wasm_buf;
    uint32_t wasm_len;
};

static pthread_once_t g_init_once = PTHREAD_ONCE_INIT;
static int g_init_ok = 0;

static void runtime_init_once(void) {
    RuntimeInitArgs args;
    memset(&args, 0, sizeof(args));
    args.mem_alloc_type = Alloc_With_System_Allocator;
    args.running_mode = Mode_Interp;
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

static void capture_exception(wasm_module_inst_t inst, char *err, size_t err_len,
                              const char *prefix) {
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

PdnInstance *pdn_rt_create(const uint8_t *wasm, uint32_t wasm_len,
                           char *err, size_t err_len) {
    if (!ensure_runtime(err, err_len)) {
        return NULL;
    }
    if (!wasm || wasm_len < 8) {
        copy_err(err, err_len, "empty wasm module");
        return NULL;
    }
    uint8_t *buf = (uint8_t *)malloc(wasm_len);
    if (!buf) {
        copy_err(err, err_len, "out of memory copying wasm");
        return NULL;
    }
    memcpy(buf, wasm, wasm_len);
    char wamr_err[256];
    wamr_err[0] = '\0';
    wasm_module_t module = wasm_runtime_load(buf, wasm_len, wamr_err, sizeof(wamr_err));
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
    p->wasm_buf = buf;
    p->wasm_len = wasm_len;
    return p;
}

void pdn_rt_destroy(PdnInstance *p) {
    if (!p) return;
    if (p->inst) wasm_runtime_deinstantiate(p->inst);
    if (p->module) wasm_runtime_unload(p->module);
    free(p->wasm_buf);
    free(p);
}

bool pdn_rt_has_function(PdnInstance *p, const char *name) {
    if (!p || !name) return false;
    return wasm_runtime_lookup_function(p->inst, name) != NULL;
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
    wasm_function_inst_t func = wasm_runtime_lookup_function(p->inst, name);
    if (!func) {
        snprintf(err, err_len, "missing wasm export: %s", name);
        return false;
    }
    if (argc > 16) {
        snprintf(err, err_len, "too many arguments for %s", name);
        return false;
    }
    uint32_t argv[17];
    memset(argv, 0, sizeof(argv));
    for (uint32_t i = 0; i < argc; i++) {
        argv[i] = (uint32_t)args[i];
    }
    wasm_exec_env_t exec_env = wasm_runtime_create_exec_env(p->inst, PDN_EXEC_STACK_SIZE);
    if (!exec_env) {
        copy_err(err, err_len, "wasm_runtime_create_exec_env failed");
        return false;
    }
    bool ok = wasm_runtime_call_wasm(exec_env, func, argc, argv);
    wasm_runtime_destroy_exec_env(exec_env);
    if (!ok) {
        capture_exception(p->inst, err, err_len, name);
        return false;
    }
    if (ret) *ret = (int32_t)argv[0];
    return true;
}

static void *checked_native(PdnInstance *p, uint32_t ptr, uint32_t len,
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
    return wasm_runtime_addr_app_to_native(p->inst, (uint64_t)ptr);
}

bool pdn_rt_write(PdnInstance *p, uint32_t ptr, const void *src, uint32_t len,
                  char *err, size_t err_len) {
    if (len == 0) return true;
    void *dst = checked_native(p, ptr, len, err, err_len);
    if (!dst) return false;
    memcpy(dst, src, len);
    return true;
}

bool pdn_rt_read(PdnInstance *p, uint32_t ptr, void *dst, uint32_t len,
                 char *err, size_t err_len) {
    if (len == 0) return true;
    void *src = checked_native(p, ptr, len, err, err_len);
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
