#pragma once
#include "phub_phaser.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
  const char *package, *game_js;
  int sounds, snapshots, scores, settlements, backdrops;
} Fixture;
PhHost fixture_host(Fixture *f);
void test_resources(const char *package);
void test_limits(const char *package);
