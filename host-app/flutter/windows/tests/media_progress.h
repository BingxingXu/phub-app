#pragma once
#include "../helpers/business/video_progress.h"
#include <atomic>
#include <cassert>

namespace phub::video::test {
// Stand-ins for the Windows worker handles. The production job matcher
// reads the same stage and percentage fields as the full library snapshot.
struct ProgressFixture {
  wire::AnalysisJob job{"owner","123456789abcdef0",std::string(32,'b')};
  struct Preparation {
    std::string key;
    std::atomic<bool> active{true};
    std::string stage="识别对白 1/2";
    bool completeDuringRead=false;
    int calls=0;
    std::string Status(bool running) {
      assert(running);
      ++calls;
      if (completeDuringRead) active=false;
      return stage;
    }
  } prep{job.id};
  struct Analysis {
    std::string key;
    std::atomic<int> progress{0};
  } analysis{job.id};
  wire::Map Args(bool preparing) const {
    using wire::V;
    return {{V("progressOnly"),V(wire::Map{{V("id"),V(job.id)},{V("jobId"),V(job.token)},
                                            {V("preparing"),V(preparing)}})}};
  }
};
}  // namespace phub::video::test
