// Windows-only file semantics. No access to the installed game's guest data.
#include "../helpers/web_store.h"
#include <filesystem>
#include <iostream>

namespace fs = std::filesystem;
using phub::web::Store;

int main() {
  const auto root = fs::temp_directory_path() /
      (L"PHub-Store-" + std::to_wstring(GetCurrentProcessId()) + L"-" + std::to_wstring(GetTickCount64()));
  if (!fs::create_directory(root)) return 1;
  struct Cleanup {
    fs::path path;
    ~Cleanup() {
      std::error_code error;
      fs::remove_all(path, error);
    }
  } cleanup{root};
  if (!fs::create_directory(root / L"A") || !fs::create_directory(root / L"B")) return 2;
  const auto guest = L"windows-guest-v1";
  const auto web = Store::Format::Web;
  Store first((root / L"A").wstring(), guest, L"meow-html", web);
  Store other((root / L"A").wstring(), guest, L"another-game", web);
  std::string data;
  const std::string saved = R"({"round":7})";
  if (!first.Read(data) || data != "{}" || !first.Save(saved)) return 3;
  if (!other.Read(data) || data != "{}") return 4;
  Store signedIn((root / L"A").wstring(), std::wstring(64, L'a'), L"meow-html", web);
  if (!signedIn.Read(data) || data != "{}" || !signedIn.Save("{\"account\":1}")) return 10;
  Store invalid((root / L"A").wstring(), L"../other", L"meow-html", web);
  if (invalid.Read(data) || invalid.Save("{}")) return 11;
  Store tv((root / L"A").wstring(), L"windows-guest-v1", L"libretv");
  Store tvUser((root / L"A").wstring(), std::wstring(64, L'a'), L"libretv");
  Store tvInvalid((root / L"A").wstring(), L"../other", L"libretv");
  const std::string entry = "\xA1\x61k\x61v";
  if (!tv.Read(data) || data != "\xA0" || !tv.Save(entry)) return 12;
  if (!tvUser.Read(data) || data != "\xA0" || tvInvalid.Read(data) || tvInvalid.Save(entry)) return 13;
  if (!tv.Read(data) || data != entry || tv.Save(std::string(1024 * 1024 + 1, 'a'))) return 14;
  Store reopened((root / L"A").wstring(), guest, L"meow-html", web);
  if (!reopened.Read(data) || data != saved) return 5;
  if (reopened.Save(std::string(phub::web::kMaxSave + 1, 'a'))) return 6;
  // A denied replace must preserve the last committed save.
  const auto path = root / L"A" / L"GameSaves" / L"windows-guest-v1" / L"meow-html.json";
  phub::web::Handle lock(CreateFileW(path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr,
                                    OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr));
  if (lock.Get() == INVALID_HANDLE_VALUE || reopened.Save("{}") || !lock.Close()) return 7;
  if (!reopened.Read(data) || data != saved || !reopened.Save("{}")) return 8;
  if (!first.Read(data) || data != "{}") return 9;
  std::cout << "PASS Windows save, isolation, reopen, quota and failed atomic replacement\n";
}
