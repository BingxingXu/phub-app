#if defined(__ANDROID__) || defined(PHUB_TINYMIX)
#include "frontend.h"
#include "adapt.h"
#include <algorithm>
#ifndef __ANDROID__
#include <fstream>
#endif
#include <memory>
#include <sstream>
#include <stdexcept>
#include <string_view>

namespace {
using namespace std;
string resource(TinyAssets assets, const char *file) {
#ifdef __ANDROID__
  string path = string("tinymix/") + file;
  unique_ptr<AAsset, decltype(&AAsset_close)> asset(
      AAssetManager_open(assets, path.c_str(), AASSET_MODE_STREAMING),
      AAsset_close);
  if (!asset)
    throw runtime_error("Missing " + path);
  string contents(AAsset_getLength(asset.get()), '\0');
  for (size_t at = 0; at < contents.size();) {
    int n =
        AAsset_read(asset.get(), contents.data() + at, contents.size() - at);
    if (n <= 0)
      throw runtime_error("Truncated " + path);
    at += n;
  }
#else
  auto path = assets / "tinymix" / file;
  auto size = std::filesystem::file_size(path);
  if (!size || size > 8388608)
    throw runtime_error("Invalid Tiny Mix resource");
  string contents(static_cast<size_t>(size), '\0');
  if (!ifstream(path, ios::binary).read(contents.data(), static_cast<streamsize>(size)))
    throw runtime_error("Truncated Tiny Mix resource");
#endif
  return contents;
}
string nextChar(const string &text, size_t &pos) {
  size_t start = pos++;
  while (pos < text.size() && (text[pos] & 192) == 128)
    ++pos;
  return text.substr(start, pos - start);
}
bool letter(char c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'); }
} // namespace
using namespace std;
void Frontend::Dictionary::load(string text) {
  records = move(text);
  for (size_t i = 0; i < records.size();) {
    starts.push_back(i);
    auto end = records.find('\n', i);
    if (end == string::npos)
      break;
    i = end + 1;
  }
}
string Frontend::Dictionary::lookup(const string &key) const {
  auto word = [&](size_t offset) {
    return string_view(records).substr(offset,
                                       records.find('\t', offset) - offset);
  };
  auto it = lower_bound(
      starts.begin(), starts.end(), key,
      [&](size_t offset, const string &value) { return word(offset) < value; });
  if (it == starts.end() || word(*it) != key)
    return {};
  size_t start = *it + key.size() + 1;
  return records.substr(start, records.find('\n', start) - start);
}
Frontend::Frontend(TinyAssets assets) {
  loadRules(resource(assets, "rules"), resource(assets, "fixes"));
  english.load(resource(assets, "en.dict"));
  chinese.load(resource(assets, "zh.dict"));
  istringstream symbols(resource(assets, "symbols")),
      words(resource(assets, "terms"));
  string key, value;
  while (getline(symbols, key))
    ids.emplace(key, ids.size());
  while (words >> key >> value)
    terms.emplace(key, value);
  if (ids.size() != 277)
    throw runtime_error("Unexpected Tiny Mix inventory");
}
string Frontend::englishWord(const string &word) const {
  string key = word;
  for (char &c : key)
    c = tolower((unsigned char)c);
  if (terms.count(key))
    return terms.at(key);
  auto sound = english.lookup(word);
  if (sound.empty())
    sound = english.lookup(key);
  if (!sound.empty())
    return sound;
  if (word.size() <= 5 && all_of(word.begin(), word.end(),
                                 [](char c) { return c >= 'A' && c <= 'Z'; })) {
    for (char c : word)
      sound += english.lookup(string(1, c));
    return sound;
  }
  for (size_t i = key.size(); i >= 3; --i) {
    auto suffix = key.substr(i);
    if (suffix.size() < 3 && suffix != "in" && suffix != "up" && suffix != "on")
      continue;
    auto tail = english.lookup(suffix);
    if (tail.empty())
      continue;
    auto head = english.lookup(key.substr(0, i));
    if (head.empty())
      continue;
    for (size_t j = 0; (j = tail.find("ˈ", j)) != string::npos; j += 2)
      tail.replace(j, 2, "ˌ");
    return head + tail;
  }
  return predict(key);
}
Phones Frontend::encode(const string &text) const {
  static const unordered_map<string, string> ipa = {
      {"A", "eɪ"}, {"I", "aɪ"}, {"O", "oʊ"}, {"W", "aʊ"}, {"Y", "ɔɪ"},
      {"T", "ɾ"},  {"ʧ", "tʃ"}, {"ʤ", "dʒ"}, {"ᵊ", "ə"},  {"ɜ", "ɜː"},
      {"ɑ", "ɑː"}, {"u", "uː"}, {"g", "ɡ"},  {"r", "ɹ"},  {"a", "æ"},
      {"ɒ", "ɑː"}, {"e", "eɪ"}, {"o", "oʊ"}, {"y", "iː"}, {"x", "k"},
      {"ç", "h"}};
  static const unordered_map<string, string> punctuation = {
      {"。", "."}, {"，", ","}, {"、", ","}, {"？", "?"},
      {"！", "!"}, {"；", ";"}, {"：", ":"}, {"\n", ","}};
  Phones out;
  auto add = [&](const string &name, int stress = 0) {
    if (out.ids.size() >= 512)
      throw length_error("Tiny Mix chunk too long");
    out.ids.push_back(ids.at(name));
    out.stress.push_back(stress);
  };
  add("<bos>");
  bool spoken = false, afterWord = false;
  for (size_t pos = 0; pos < text.size();) {
    if (letter(text[pos])) {
      auto start = pos++;
      while (
          pos < text.size() &&
          (letter(text[pos]) || (text[pos] == '\'' && pos + 1 < text.size() &&
                                 letter(text[pos + 1]))))
        ++pos;
      auto sound = englishWord(text.substr(start, pos - start));
      if (afterWord)
        add("<sp>");
      int stress = 0;
      for (size_t i = 0; i < sound.size();) {
        string c = nextChar(sound, i);
        if (c == "ˈ" || c == "ˌ") {
          stress = c == "ˈ" ? 1 : 2;
          continue;
        }
        string ph = "en/" + (ipa.count(c) ? ipa.at(c) : c);
        if (!ids.count(ph))
          continue;
        bool vowel = ids.at(ph) >= ids.at("en/ə");
        add(ph, vowel ? stress : 0);
        if (vowel)
          stress = 0;
        afterWord = spoken = true;
      }
      continue;
    }
    auto start = pos;
    string c = nextChar(text, pos);
    if (c.size() == 3 && c >= "㐀" && c <= "鿿") {
      while (pos + 3 <= text.size() && text.compare(pos, 3, "㐀") >= 0 &&
             text.compare(pos, 3, "鿿") <= 0)
        pos += 3;
      string part = text.substr(start, pos - start);
      vector<string> initials, finals;
      for (size_t offset = 0; offset < part.size();) {
        size_t len = min<size_t>(part.size() - offset, 24);
        string pronunciation;
        for (; len > 0; len -= 3) {
          pronunciation = chinese.lookup(part.substr(offset, len));
          if (!pronunciation.empty())
            break;
        }
        if (!len) {
          initials.push_back("");
          finals.push_back("");
          offset += 3;
          continue;
        }
        istringstream words(pronunciation);
        string py;
        while (words >> py) {
          string initial, final;
          change(py, initial, final);
          initials.push_back(initial);
          finals.push_back(final);
        }
        offset += len;
      }
      Context context(part);
      context.apply(part, initials, finals, false);
      for (size_t k = 0; k + 1 < finals.size(); ++k) {
        auto &f = finals[k];
        auto &next = finals[k + 1];
        if (f.empty() || next.empty())
          continue;
        if (f.back() == '3' && next.back() == '3')
          f.back() = '2';
        if (part.compare(k * 3, 3, "不") == 0 && next.back() == '4')
          f.back() = '2';
        if (part.compare(k * 3, 3, "一") == 0 && f.back() == '1' &&
            !context.lex.count(k * 3) && next.back() != '5')
          f.back() = next.back() == '4' ? '2' : '4';
      }
      context.apply(part, initials, finals, true);
      for (size_t k = 0; k < finals.size(); k++) {
        if (!ids.count("zh/" + finals[k]))
          continue;
        if (!initials[k].empty() && ids.count("zh/" + initials[k]))
          add("zh/" + initials[k]);
        add("zh/" + finals[k]);
        spoken = afterWord = true;
      }
      continue;
    }
    if (punctuation.count(c))
      c = punctuation.at(c);
    if (ids.count(c) && spoken) {
      add(c);
      afterWord = false;
    }
  }
  if (!spoken)
    return {};
  add("<eos>");
  return out;
}
#endif
