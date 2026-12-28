#pragma once
#include <functional>
class SoftwareRenderer final : public LynxWindowlessRenderer {
 public:
  SoftwareRenderer() : LynxWindowlessRenderer(kRendererTypeSoftware) {}
  std::function<void(const uint8_t*,size_t,size_t)> present;
  bool OnSoftwarePresent(const void *pixels, size_t stride, size_t height) override {
    if (present) present(static_cast<const uint8_t*>(pixels),stride,height);
    return true;
  }
  void OnPostTask(lynx_task_t task, uint64_t delay) override {
    auto self = shared_from_this();
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay), dispatch_get_main_queue(), ^{
      self->RunTask(task);
    });
  }
};
