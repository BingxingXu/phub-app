#pragma once
#if defined(_MSC_VER) && __has_include(<winrt/Windows.Devices.Bluetooth.Advertisement.h>) && \
    __has_include(<winrt/Windows.Storage.Streams.h>) && \
    __has_include(<winrt/Windows.Devices.Bluetooth.GenericAttributeProfile.h>)
#define PHUB_BLE 1
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Foundation.Metadata.h>

namespace phub::local {
inline bool BleAvailable() noexcept {
  using Info = winrt::Windows::Foundation::Metadata::ApiInformation;
  try {
    return Info::IsTypePresent(L"Windows.Devices.Bluetooth.GenericAttributeProfile.GattSession") &&
           Info::IsPropertyPresent(L"Windows.Devices.Bluetooth.BluetoothLEDevice", L"BluetoothDeviceId");
  } catch (...) { return false; }
}
}  // namespace phub::local
#endif
