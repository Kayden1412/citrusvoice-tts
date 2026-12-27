cmake_minimum_required(VERSION 3.14)
project(pdnwasm C)

set(CMAKE_C_STANDARD 99)
set(CMAKE_C_STANDARD_REQUIRED ON)

# Path to a WAMR source checkout (tested with commit e2666d712d07d3a156f040659eb1751d7f3f0ba6).
set(WAMR_ROOT_DIR "" CACHE PATH "WAMR source directory")
if (NOT WAMR_ROOT_DIR)
  message(FATAL_ERROR "Set -DWAMR_ROOT_DIR=/path/to/wasm-micro-runtime")
endif ()

if (NOT DEFINED WAMR_BUILD_PLATFORM)
  set(WAMR_BUILD_PLATFORM "android")
endif ()
if (NOT DEFINED WAMR_BUILD_TARGET)
  set(WAMR_BUILD_TARGET "AARCH64")
endif ()

# AOT-only runtime: pdn.aot is compiled ahead of time by wamrc (see README.md).
set(WAMR_BUILD_INTERP 0)
set(WAMR_BUILD_FAST_INTERP 0)
set(WAMR_BUILD_SIMD 1)
set(WAMR_BUILD_WASM_SPEC2 1)
set(WAMR_BUILD_AOT 1)
set(WAMR_BUILD_JIT 0)
set(WAMR_BUILD_FAST_JIT 0)
set(WAMR_BUILD_LIBC_BUILTIN 0)
set(WAMR_BUILD_LIBC_WASI 0)
set(WAMR_BUILD_MULTI_MODULE 0)
set(WAMR_BUILD_LIB_PTHREAD 0)
set(WAMR_BUILD_TAIL_CALL 0)
set(WAMR_BUILD_GC 0)
set(WAMR_BUILD_STRINGREF 0)
set(WAMR_BUILD_DEBUG_INTERP 0)
set(WAMR_BUILD_THREAD_MGR 0)
set(WAMR_BUILD_MIN_WASM_STACK_SIZE 0)
# The PMEM/hardware-bounds signal path and blocking-op wakeup signals are not
# needed by pdn.wasm and keep the runtime smaller and safer inside an app.
set(WAMR_DISABLE_HW_BOUND_CHECK 1)
set(WAMR_DISABLE_WAKEUP_BLOCKING_OP 1)

include(${WAMR_ROOT_DIR}/build-scripts/runtime_lib.cmake)

add_library(pdnwasm SHARED pdn_rt.c pdn_jni.c ${WAMR_RUNTIME_LIB_SOURCE})
# --no-as-needed keeps DT_NEEDED for libc/libm/liblog even with empty stub
# libraries (Android's linker resolves __errno_location, fmin, clock_gettime,
# etc. only from DT_NEEDED libraries; AOT adds fmin/fmax/rint/trunc).
target_link_libraries(pdnwasm "-Wl,--no-as-needed" c m log "-Wl,--as-needed")
target_link_options(pdnwasm PRIVATE
  "-Wl,--gc-sections"
  "-Wl,--exclude-libs,ALL"
  "-Wl,-z,max-page-size=16384"
  "-Wl,-z,common-page-size=16384")
