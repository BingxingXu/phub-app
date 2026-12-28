#pragma once
#include <atomic>
#include <condition_variable>
#include <deque>
#include <mutex>
#include "phub_phaser.h"

// QuickJS records a stack bound when the VM is created. Keep the same thread
// across frames, visibility changes and shutdown, with room above the JS limit.
class SessionThread {
  using Task = void (^)(void);
  std::mutex mutex;
  std::condition_variable condition;
  std::deque<Task> tasks;
  bool stopping = false, stopped = false;
  NSThread *worker = nil;
 public:
  std::atomic<PhGame *> game{nullptr};
  unsigned closeCount = 0;
  void start() {
    worker = [[NSThread alloc] initWithBlock:^{
      for (;;) {
        @autoreleasepool {
          std::unique_lock lock(mutex);
          condition.wait(lock, [this] { return stopping || !tasks.empty(); });
          if (stopping) break;
          Task task = tasks.front();
          tasks.pop_front();
          lock.unlock();
          task();
        }
      }
      if (game) {
        ph_close(game.exchange(nullptr));
        ++closeCount;
      }
      std::lock_guard lock(mutex);
      stopped = true;
      condition.notify_one();
    }];
    worker.name = @"PHub Phaser";
    worker.stackSize = 4 * 1024 * 1024;
    [worker start];
  }
  void post(Task task) {
    std::lock_guard lock(mutex);
    if (!stopping) {
      tasks.push_back([task copy]);
      condition.notify_one();
    }
  }
  void stop() {
    if (!worker) return;
    std::unique_lock lock(mutex);
    if (game) ph_interrupt(game);
    stopping = true;
    tasks.clear();
    condition.notify_one();
    condition.wait(lock, [this] { return stopped; });
    worker = nil;
  }
};
