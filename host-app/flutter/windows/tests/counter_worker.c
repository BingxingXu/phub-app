// Link with the same QuickJS source as the service worker.
#include <assert.h>
#include "score_source.h"

typedef struct ScoreWorker ScoreWorker;
#include <stdio.h>
#include <string.h>
ScoreWorker *ph_score_create(const PhScript*, const char*);
static ScoreWorker *ph_score_open(const char *id) {
  for (const PhScript *p=phScripts; p->id; ++p) {
    if (strcmp(id,p->id)) continue;
    char path[96], script[513 * 1024 + 1];
    snprintf(path,sizeof(path),"service-modules/%s.js",p->digest);
    FILE *file = fopen(path,"rb");
    assert(file);
    size_t n = fread(script,1,sizeof(script)-1,file);
    fclose(file);
    script[n]=0;
    return ph_score_create(p,script);
  }
  return NULL;
}
int ph_score_state(ScoreWorker *, int, int, int *, int *);
void ph_score_close(ScoreWorker *);

int main(void) {
  assert(!ph_score_open("unreviewed"));
  ScoreWorker *a = ph_score_open(phScripts[0].id);
  ScoreWorker *b = ph_score_open(phScripts[1].id);
  int value, revision;
  assert(a && b && a != b);
  assert(ph_score_state(a, 7, 0, &value, &revision) && value == 7 && revision == 1);
  assert(ph_score_state(b, -1, 0, &value, &revision) && value == 3 && revision == 0);
  assert(!ph_score_state(b, 2, 0, &value, &revision));
  assert(ph_score_state(b, 5, 0, &value, &revision) && value == 5 && revision == 1);
  assert(!ph_score_state(b, 7, 0, &value, &revision));
  assert(ph_score_state(b, 7, 1, &value, &revision) && value == 7 && revision == 2);
  assert(!ph_score_state(b, 9, 2, &value, &revision));
  assert(ph_score_state(b, 3, 2, &value, &revision) && value == 3 && revision == 3);
  assert(ph_score_state(a, -1, 1, &value, &revision) && value == 7 && revision == 1);
  for (int bad = 6; bad <= 8; ++bad) {
    ScoreWorker *invalid = ph_score_open(phScripts[1].id);
    assert(invalid && !ph_score_state(invalid, bad, 0, &value, &revision));
    ph_score_close(invalid);
  }
  ph_score_close(a);
  ph_score_close(b);
  return 0;
}
