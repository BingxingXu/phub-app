#pragma once
#if defined(_MSC_VER) && __has_include(<winrt/Windows.Devices.Bluetooth.Advertisement.h>) && \
    __has_include(<winrt/Windows.Storage.Streams.h>) && \
    __has_include(<winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>)
#define PHUB_BLE 1
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Storage.Streams.h>
#include <winrt/Windows.Foundation.Collections.h>
#include <winrt/Windows.Foundation.Metadata.h>
#include <winrt/Windows.Devices.Bluetooth.h>
#include <winrt/Windows.Devices.Bluetooth.Advertisement.h>
#include <winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>
#include <algorithm>
#include <mutex>
#include <memory>
#include <vector>
#include "storage.h"

namespace phub::local {
namespace bt = winrt::Windows::Devices::Bluetooth;
namespace adv = bt::Advertisement;
namespace gatt = bt::GenericAttributeProfile;
namespace wf = winrt::Windows::Foundation;

// WinRT callbacks only write into the current scan's bounded inbox. The
// platform thread owns all connections, timers and Flutter responses.
class BleSession {
  struct Found {
    uint64_t address;
    std::string name;
    int signal;
    bool connectable;
  };
  struct Inbox {
    std::mutex mutex;
    std::vector<Found> rows;
  };
  struct Device {
    Found found;
    std::string id = Scope();
    ULONGLONG deadline = 0;
    bool connected = false;
    wf::IAsyncOperation<bt::BluetoothLEDevice> opening{nullptr};
    wf::IAsyncOperation<gatt::GattSession> creating{nullptr};
    bt::BluetoothLEDevice device{nullptr};
    gatt::GattSession session{nullptr};

    explicit Device(Found data) : found(std::move(data)) {}
    void Close() noexcept {
      try { if (opening) opening.Cancel(); } catch (...) {}
      try { if (creating) creating.Cancel(); } catch (...) {}
      try { if (session) session.MaintainConnection(false); } catch (...) {}
      try { if (session) session.Close(); } catch (...) {}
      try { if (device) device.Close(); } catch (...) {}
      opening = nullptr;
      creating = nullptr;
      session = nullptr;
      device = nullptr;
      deadline = 0;
      connected = false;
    }

    void Poll() {
      if (!deadline && !connected) return;
      if (deadline && GetTickCount64() >= deadline) throw Failure{"timeout"};
      if (opening && opening.Status() != wf::AsyncStatus::Started) {
        device = opening.GetResults();
        opening = nullptr;
        if (!device) throw Failure{"unavailable"};
        creating = gatt::GattSession::FromDeviceIdAsync(device.BluetoothDeviceId());
      }
      if (creating && creating.Status() != wf::AsyncStatus::Started) {
        session = creating.GetResults();
        creating = nullptr;
        if (!session || !session.CanMaintainConnection()) throw Failure{"unavailable"};
        session.MaintainConnection(true);
      }
      if (session && session.SessionStatus() == gatt::GattSessionStatus::Active) {
        connected = true;
        deadline = 0;
      } else if (connected) {
        throw Failure{"disconnected"};
      }
    }
  };

 public:
  struct Service {
    std::string uuid;
    std::vector<std::pair<std::string,int>> characteristics;
  };
  struct Inspection {
    const std::string token = Scope();
    std::string handle, name, ticket;
    ULONGLONG deadline = GetTickCount64()+35000, expiry = 0;
    bool failed = false;
    std::vector<Service> services;
    bool Active() const { return !failed && ticket.empty(); }

    wf::IAsyncOperation<gatt::GattDeviceServicesResult> discovery{nullptr};
    wf::IAsyncOperation<gatt::GattCharacteristicsResult> reading{nullptr};
    wf::IAsyncOperation<gatt::GattReadResult> modelRead{nullptr};
    std::vector<uint8_t> modelBytes;
    std::vector<gatt::GattDeviceService> pending;
    size_t total = 0;

    void Release() noexcept {
      try { if (discovery) discovery.Cancel(); } catch (...) {}
      try { if (reading) reading.Cancel(); } catch (...) {}
      try { if (modelRead) modelRead.Cancel(); } catch (...) {}
      modelRead = nullptr;
      discovery = nullptr;
      reading = nullptr;
      for (auto& service : pending) {
        try { service.Close(); } catch (...) {}
      }
      pending.clear();
    }
    ~Inspection() { Release(); }

    static std::string Uuid(const winrt::guid& uuid) {
      auto value = winrt::to_string(winrt::to_hstring(uuid));
      if (value.size() == 38 && value.front() == '{') value = value.substr(1,36);
      for (char& c : value) if (c >= 'A' && c <= 'F') c += 'a'-'A';
      return value;
    }

    void Poll(Device& row) {
      if (GetTickCount64() >= deadline || (!row.connected && !row.deadline)) throw Failure{"probe_failed"};
      if (!row.connected) return;
      if (!discovery && !reading && !modelRead) {
        discovery = row.device.GetGattServicesAsync(bt::BluetoothCacheMode::Uncached);
        return;
      }
      if (discovery) {
        if (discovery.Status() == wf::AsyncStatus::Started) return;
        auto result = discovery.GetResults();
        discovery = nullptr;
        if (result.Status() != gatt::GattCommunicationStatus::Success || result.Services().Size() > 64)
          throw Failure{"probe_failed"};
        for (const auto& service : result.Services()) pending.push_back(service);
        std::reverse(pending.begin(),pending.end());
      } else if (modelRead) {
        // A missing or unreadable model must not discard the discovered GATT table.
        try {
          if (modelRead.Status() == wf::AsyncStatus::Started) return;
          if (modelRead.Status() == wf::AsyncStatus::Completed) {
            auto value = modelRead.GetResults();
            if (value.Status() == gatt::GattCommunicationStatus::Success && value.Value() &&
                value.Value().Length() && value.Value().Length() <= 128) {
              auto reader = winrt::Windows::Storage::Streams::DataReader::FromBuffer(value.Value());
              modelBytes.resize(value.Value().Length());
              reader.ReadBytes(modelBytes);
            }
          }
        } catch (...) { modelBytes.clear(); }
        modelRead = nullptr;
        pending.back().Close();
        pending.pop_back();
      } else {
        if (reading.Status() == wf::AsyncStatus::Started) return;
        auto result = reading.GetResults();
        reading = nullptr;
        if (result.Status() != gatt::GattCommunicationStatus::Success || result.Characteristics().Size() > 512-total)
          throw Failure{"probe_failed"};
        Service service{Uuid(pending.back().Uuid()),{}};
        for (const auto& c : result.Characteristics()) {
          service.characteristics.emplace_back(Uuid(c.Uuid()),static_cast<int>(c.CharacteristicProperties()) & 255);
          if (!modelRead && modelBytes.empty() && service.uuid == "0000180a-0000-1000-8000-00805f9b34fb" &&
              service.characteristics.back().first == "00002a24-0000-1000-8000-00805f9b34fb" &&
              (service.characteristics.back().second & 2)) {
            try { modelRead = c.ReadValueAsync(bt::BluetoothCacheMode::Uncached); } catch (...) {}
          }
          ++total;
        }
        services.push_back(std::move(service));
        if (modelRead) return;
        pending.back().Close();
        pending.pop_back();
      }
      if (!pending.empty()) {
        reading = pending.back().GetCharacteristicsAsync(bt::BluetoothCacheMode::Uncached);
      } else {
        expiry = GetTickCount64()+120000;
        ticket = Scope();
        row.Close();
      }
    }
  };
 private:
  std::unique_ptr<Inspection> probe_;
  void ResetProbe() {
    if (!probe_) return;
    if (probe_->Active()) {
      probe_->Release();
      for (auto& device : devices_) if (device.id == probe_->handle) device.Close();
    }
    probe_.reset();
  }

  std::shared_ptr<Inbox> inbox_;
  adv::BluetoothLEAdvertisementWatcher watcher_{nullptr};
  std::vector<Device> devices_;
  std::map<std::string, std::string> offline_;
  std::string requested_;
  ULONGLONG stop_at_ = 0;
  std::string status_ = "只连接你信任的设备。离开页面或窗口失焦时断开连接。";

  void Stop() noexcept {
    requested_.clear();
    inbox_.reset();
    try { if (watcher_) watcher_.Stop(); } catch (...) {}
    watcher_ = nullptr;
    stop_at_ = 0;
  }

  void Connect(Device& device) {
    if (device.connected || device.deadline) return;
    if (std::count_if(devices_.begin(), devices_.end(), [](const Device& d) {
          return d.connected || d.deadline;
        }) >= 4) throw Failure{"busy"};
    Stop();
    device.opening = bt::BluetoothLEDevice::FromBluetoothAddressAsync(device.found.address);
    device.deadline = GetTickCount64() + 15000;
    status_ = "正在连接设备…";
  }

  void Scan(const std::string& target = std::string()) {
    if (watcher_) return;
    devices_.erase(std::remove_if(devices_.begin(), devices_.end(), [](const Device& item) {
      return !item.connected && !item.deadline;
    }), devices_.end());
    auto inbox = std::make_shared<Inbox>();
    adv::BluetoothLEAdvertisementWatcher watcher;
    watcher.ScanningMode(adv::BluetoothLEScanningMode::Active);
    watcher.Received([inbox,target](const auto&, const adv::BluetoothLEAdvertisementReceivedEventArgs& event) noexcept {
      try {
        const auto address = event.BluetoothAddress();
        if (!address || (!target.empty() && std::to_string(address) != target)) return;
        const auto type = event.AdvertisementType();
        if (!target.empty() && type != adv::BluetoothLEAdvertisementType::ConnectableUndirected &&
            type != adv::BluetoothLEAdvertisementType::ConnectableDirected) return;
        auto name = winrt::to_string(event.Advertisement().LocalName());
        if (name.size() > 128 || name.find_first_of("\r\n\t") != std::string::npos ||
            name.find('\0') != std::string::npos) name.clear();
        std::lock_guard<std::mutex> lock(inbox->mutex);
        for (auto& item : inbox->rows) {
          if (item.address != address) continue;
          if (!name.empty()) item.name = name;
          return;
        }
        if (inbox->rows.size() < 40)
          inbox->rows.push_back({address, name, event.RawSignalStrengthInDBm(),
            type == adv::BluetoothLEAdvertisementType::ConnectableUndirected ||
            type == adv::BluetoothLEAdvertisementType::ConnectableDirected});
      } catch (...) {}
    });
    watcher.Start();
    watcher_ = watcher;
    inbox_ = std::move(inbox);
    stop_at_ = GetTickCount64() + 10000;
    requested_ = target;
    status_ = target.empty() ? "正在查找附近设备…" : "正在查找已保存的设备…";
  }

 public:
  static bool Available() noexcept {
    try {
      return wf::Metadata::ApiInformation::IsTypePresent(L"Windows.Devices.Bluetooth.GenericAttributeProfile.GattSession") &&
             wf::Metadata::ApiInformation::IsPropertyPresent(L"Windows.Devices.Bluetooth.BluetoothLEDevice", L"BluetoothDeviceId");
    } catch (...) { return false; }
  }

  std::string Inspect(const std::string& owner, const std::string& id) {
    Tick();
    if (probe_ && probe_->Active()) throw Failure{"busy"};
    auto row = std::find_if(devices_.begin(),devices_.end(),[&](const Device& d){ return d.id == id; });
    if (row == devices_.end() || !row->found.connectable) throw Failure{"invalid"};
    if (row->connected || row->deadline) throw Failure{"busy"};
    auto next = std::make_unique<Inspection>();
    next->handle = id;
    auto saved = DeviceBookmarks(owner);
    auto name = saved.find(std::to_string(row->found.address));
    next->name = name == saved.end() ? row->found.name : name->second;
    if (next->name.empty() || Wide(next->name).size() > 80) next->name = "未命名设备";
    Act("connect",id);
    probe_ = std::move(next);
    return probe_->token;
  }
  const Inspection& ProbeStatus(const std::string& id,const std::string& token) {
    Tick();
    if (!probe_ || probe_->handle != id || probe_->token != token) throw Failure{"probe_expired"};
    if (probe_->failed) throw Failure{"probe_failed"};
    return *probe_;
  }
  void CancelProbe(const std::string& id,const std::string& token) {
    if (probe_ && probe_->handle == id && probe_->token == token) ResetProbe();
  }
  void Bind(const std::string& owner,const std::string& id,const std::string& ticket,const std::string& name,const std::string& binding) {
    if (!probe_ || probe_->handle != id || ticket.empty() || probe_->ticket != ticket ||
        GetTickCount64() >= probe_->expiry) throw Failure{"probe_expired"};
    auto label = Wide(name);
    if (label.empty() || label.size() > 80 || label.find_first_not_of(L" \t\r\n") == std::wstring::npos ||
        std::any_of(label.begin(),label.end(),[](wchar_t c){ return c < 32 || (c >= 127 && c <= 159) ||
           (c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069); })) throw Failure{"invalid"};
    ResetProbe();
    for (const auto& row : devices_) if (row.id == id) {
      DeviceBookmarks(owner,std::to_string(row.found.address),name,binding);
      return;
    }
    throw Failure{"probe_expired"};
  }

  ~BleSession() { Close(); }
  void Close() noexcept {
    ResetProbe();
    Stop();
    for (auto& item : devices_) item.Close();
    devices_.clear();
  }

  void Tick() {
    if (inbox_) {
      std::vector<Found> rows;
      {
        std::lock_guard<std::mutex> lock(inbox_->mutex);
        rows = inbox_->rows;
      }
      if (watcher_.Status() == adv::BluetoothLEAdvertisementWatcherStatus::Aborted) {
        Stop();
        status_ = "无法扫描，请检查蓝牙开关和系统权限。";
      } else if (GetTickCount64() >= stop_at_) {
        status_ = requested_.empty() ? "扫描结束。" : "未找到已保存的设备。";
        Stop();
      }
      if (watcher_) for (const auto& row : rows) {
        auto it = std::find_if(devices_.begin(), devices_.end(),
            [&](const Device& item) { return item.found.address == row.address; });
        if (it != devices_.end()) it->found = row;
        else if (devices_.size() < 40) {
          devices_.emplace_back(row);
          auto& device = devices_.back();
          const auto key = std::to_string(row.address);
          auto saved = offline_.find(key);
          if (saved != offline_.end()) device.id = saved->second;
          if (!requested_.empty() && key == requested_ && saved != offline_.end()) {
            Stop();
            try { Connect(device); }
            catch (...) { device.Close(); status_ = "无法连接，请检查设备和蓝牙权限。"; }
            break;
          }
        }
      }
    }
    for (auto& item : devices_) {
      try { item.Poll(); }
      catch (...) {
        status_ = item.connected ? "已断开连接。" : "连接失败或超时，请检查设备和蓝牙权限。";
        item.Close();
      }
      if (probe_ && probe_->Active() && item.id == probe_->handle) {
        try { probe_->Poll(item); }
        catch (...) {
          probe_->failed = true;
          probe_->Release();
          item.Close();
        }
        if (!probe_->Active()) status_ = probe_->failed ? "只读检测失败。" : "已完成只读检测，连接已释放。";
      }
    }
  }

  void Act(const std::string& action, const std::string& id, const std::string& owner = std::string()) {
    if (action == "stop") {
      ResetProbe();
      Stop();
      status_ = "扫描已停止。";
      return;
    }
    if (action == "disconnect" && !requested_.empty() && offline_.at(requested_) == id) {
      Stop();
      status_ = "已取消连接。";
      return;
    }
    Tick();
    if (action == "list") return;
    ResetProbe();
    if (action == "scan") return Scan();
    auto it = std::find_if(devices_.begin(), devices_.end(),
        [&](const Device& item) { return item.id == id; });
    if (it == devices_.end() && action == "connect" && !owner.empty()) {
      for (const auto& entry : offline_) {
        if (entry.second != id || !DeviceBookmarks(owner).count(entry.first)) continue;
        Stop();
        return Scan(entry.first);
      }
    }
    if (it == devices_.end()) throw Failure{"invalid"};
    if (action == "disconnect") {
      it->Close();
      status_ = "已断开连接。";
      return;
    }
    if (action != "connect" || !it->found.connectable) throw Failure{"invalid"};
    Connect(*it);
  }

  bool Scanning() const { return static_cast<bool>(watcher_); }
  const std::string& Status() const { return status_; }
  void Bookmark(const std::string& owner, const std::string& id, bool remember) {
    ResetProbe();
    for (auto& item : devices_) {
      if (item.id != id) continue;
      if (remember && !item.found.connectable) throw Failure{"invalid"};
      auto name = item.found.name.empty() ? "未命名设备" : item.found.name;
      DeviceBookmarks(owner, std::to_string(item.found.address), remember ? name : "");
      if (!remember) item.Close();
      return;
    }
    if (!remember) {
      for (const auto& entry : offline_) {
        if (entry.second == id) {
          if (entry.first == requested_) { Stop(); status_ = "已取消连接。"; }
          DeviceBookmarks(owner, entry.first);
          return;
        }
      }
    }
    throw Failure{"invalid"};
  }

  template<class Add> void Rows(const std::string& owner, Add add) {
    SavedDevices links;
    auto remaining = DeviceBookmarks(owner, {}, {}, {}, &links);
    for (const auto& item : devices_) {
      const auto& found = item.found;
      std::string state = item.connected ? "已连接" : item.deadline ? "正在连接" :
                          found.connectable ? "可以连接" : "仅广播";
      const auto saved = remaining.find(std::to_string(found.address));
      const bool remembered = saved != remaining.end();
      add(item.id, remembered ? saved->second : found.name.empty() ? "未命名设备" : found.name,
          state + " · " + std::to_string(found.signal) + " dBm",
          found.connectable, item.connected, item.deadline != 0, remembered, false,links[std::to_string(found.address)]);
      if (remembered) remaining.erase(saved);
    }
    std::map<std::string, std::string> next;
    for (const auto& entry : remaining) {
      auto id = offline_.find(entry.first);
      auto handle = id == offline_.end() ? Scope() : id->second;
      next[entry.first] = handle;
      const bool searching = requested_ == entry.first;
      add(handle, entry.second, std::string(searching ? "正在查找设备…" : "未连接"), false, false, searching, true, true,links[entry.first]);
    }
    if (!requested_.empty() && !next.count(requested_)) Stop();
    offline_ = std::move(next);
  }
};
}  // namespace phub::local
#endif
