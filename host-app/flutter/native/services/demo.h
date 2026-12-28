#pragma once
#include <stddef.h>
#include <stdint.h>

// Available only with the service-demo Cargo feature. The template points to
// immutable static data. All other functions are serialized by the page owner.
extern "C" {
const uint8_t *phub_demo_template(size_t *size);
void *phub_demo_bind(const uint8_t *data, size_t size, const uint8_t *binding, size_t length);
size_t phub_demo_dispatch(void *handle, uint32_t op, const uint8_t *input,
                          size_t size, uint8_t *output, size_t capacity);
void phub_demo_free(void *handle);
}
