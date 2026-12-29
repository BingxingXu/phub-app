#pragma once
#include "phub_phaser.h"

// Only approved embedded packages. Use the normal ph_* session API
// and release on its owner thread with ph_close. WAV data has static lifetime.
#ifdef __cplusplus
extern "C" {
#endif
typedef struct PhStarsHost {
  const char *appID;  // Immutable; must outlive the session.
  void *user;
  void (*audio)(void *, const uint8_t *, size_t, double);
#ifdef __cplusplus
  bool lanV1 = false;
#else
  _Bool lanV1;
#endif
} PhStarsHost;

typedef void (*PhStageEmit)(void *, const char *, const char *);
PhGame *ph_stage_open(PhStarsHost *host, PhError *error, PhStageEmit emit);

// The host and its user context must outlive the session.
PhGame *ph_stars_open(PhStarsHost *host, PhError *error);
#ifdef __cplusplus
}
#endif
