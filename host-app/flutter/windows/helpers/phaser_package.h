#pragma once
#include "phub_phaser.h"

extern "C" {
struct PhPackageHost {
  void* user;
  void (*audio)(void*, const uint8_t*, size_t, double);
};
typedef void (*PhPackageEmit)(void*, const char*, const char*);
PhGame* ph_package_open_events(const char* id, const char* digest, PhPackageHost* host,
                               PhError* error, PhPackageEmit emit);
PhGame* ph_package_open(const char* id, const char* digest, PhPackageHost* host, PhError* error);
}
