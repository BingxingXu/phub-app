#include "../helpers/lynx/storage_schema.h"
#include <cassert>
using phub::lynx_host::StorageValueAllowed;
using phub::packages::StoragePolicy;

int main() {
  using phub::packages::StorageIndex;
  std::vector<StoragePolicy> apps{{{"one","",L"",L""}, "key", "", {}, {}}};
  assert(StorageIndex(apps, nullptr) == 0);
  auto second = apps.front();
  second.app.id = "two";
  apps.push_back(second);
  assert(StorageIndex(apps, nullptr) == apps.size());
  assert(StorageIndex(apps, L"") == apps.size());
  assert(StorageIndex(apps, L"--app=three") == apps.size());
  assert(StorageIndex(apps, L"--app=two") == 1);
  // Substitute address classification only. Production uses WinHttpCrackUrl.
  const auto address = [](const nlohmann::json& v) { return v == "https://example.org"; };
  StoragePolicy policy{{}, "", "settings", {"a", "b"}, {"c", "d"}};
  auto allowed = [&](const std::string& data) {
    return StorageValueAllowed(policy, "settings", data, address);
  };
  assert(allowed(R"({"a":"https://example.org","b":"https://example.org","c":"","d":"https://example.org"})"));
  assert(allowed(R"({"a":"https://example.org","b":"https://example.org"})"));
  assert(!allowed(R"({"a":"https://example.org"})"));
  assert(!allowed(R"({"a":"","b":"https://example.org"})"));
  assert(!allowed(R"({"a":"https://example.org","b":"https://example.org","token":""})"));
  assert(!allowed(R"({"a":"https://example.org","b":"https://example.org","c":null})"));
  assert(!allowed(R"({"a":"bad","a":"https://example.org","b":"https://example.org"})"));
  assert(!allowed("[]"));
  assert(StorageValueAllowed(policy, "other", "ok", address));
  policy = {{}, "draft", "", {}, {}};
  assert(!allowed("plain"));
  assert(StorageValueAllowed(policy, "draft", "plain", address));
  assert(!StorageValueAllowed(policy, "draft", std::string(65537, 'x'), address));
  assert(!StorageValueAllowed(StoragePolicy{}, "draft", "plain", address));
}
