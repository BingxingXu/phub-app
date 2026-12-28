#pragma once
#include "turn.h"
#include "roles.h"
#include <opencv2/imgcodecs.hpp>
#include <opencv2/imgproc.hpp>
#include <opencv2/objdetect.hpp>
#include <opencv2/videoio.hpp>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>

namespace phub::local {
// Open, read and release on the same thread. The UI and scanner jobs
// exchange one frame at a time, without a growing queue or a recording.
class ScanCamera {
  std::mutex mutex;
  std::condition_variable changed;
  bool stopped = false;
  cv::Mat frame;
  std::thread reader;

  void Read() noexcept {
    try {
      cv::VideoCapture capture(0, cv::CAP_MSMF);
      if (capture.isOpened()) {
        capture.set(cv::CAP_PROP_FRAME_WIDTH, 640);
        capture.set(cv::CAP_PROP_FRAME_HEIGHT, 480);
        for (;;) {
          std::unique_lock<std::mutex> lock(mutex);
          if (!changed.wait_for(lock, std::chrono::seconds(5), [&] { return stopped || frame.empty(); }) ||
              stopped) break;
          lock.unlock();
          cv::Mat pixels;
          if (!capture.read(pixels) || pixels.empty()) break;
          lock.lock();
          if (stopped) break;
          frame = std::move(pixels);
          changed.notify_all();
        }
      }
    } catch (...) {}
    Stop();
  }

 public:
  ScanCamera() : reader(&ScanCamera::Read, this) {}
  ~ScanCamera() {
    Stop();
    if (reader.joinable()) reader.join();
  }
  void Stop() {
    std::lock_guard<std::mutex> lock(mutex);
    stopped = true;
    changed.notify_all();
  }
  cv::Mat Next() {
    std::unique_lock<std::mutex> lock(mutex);
    if (!changed.wait_for(lock, std::chrono::seconds(8), [&] { return stopped || !frame.empty(); }) ||
        stopped) throw Failure{"camera_unavailable"};
    auto pixels = std::move(frame);
    changed.notify_all();
    return pixels;
  }
};

inline std::string ReadQR(ScanCamera* camera, Photo* album, std::vector<uint8_t>& preview) {
  cv::Mat pixels;
  if (camera) {
    pixels = camera->Next();
  } else {
    if (!album || album->rgb.empty()) throw Failure{"qr_missing"};
    cv::Mat rgb(album->height, album->width, CV_8UC3, album->rgb.data());
    cv::cvtColor(rgb, pixels, cv::COLOR_RGB2BGR);
  }
  const auto qr = cv::QRCodeDetector().detectAndDecode(pixels);
  if (!qr.empty()) {
    if (camera) camera->Stop();
    return qr;
  }
  if (!camera) throw Failure{"qr_missing"};
  if (!cv::imencode(".jpg", pixels, preview) || preview.size() > 1024 * 1024)
    throw Failure{"camera_unavailable"};
  return {};
}
}  // namespace phub::local
