#pragma once
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
// Sizes in bytes. Calls are synchronous, output is UTF-8 without a terminator.
// A worker belongs to exactly one analysis thread and one selected digest.
size_t phub_hook_describe(const uint8_t *code, size_t size, uint8_t *out, size_t capacity);
void *phub_hook_open(const uint8_t *code, size_t size, const char *digest);
size_t phub_hook_analyze(void *worker, const uint8_t *input, size_t size, uint8_t *out, size_t capacity);
void phub_hook_close(void *worker);

// Separate service store. Serialize start/invoke/poll/close on one isolate.
// Always release with phub_service_close, including on a zero-length reply.
void *phub_service_open(const uint8_t *code, size_t size, const char *digest);
size_t phub_service_step(void *worker, const uint8_t *input, size_t size, uint8_t *out, size_t capacity);
void phub_service_close(void *worker);
#ifdef __cplusplus
}
#endif
