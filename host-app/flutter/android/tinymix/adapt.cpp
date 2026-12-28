#if defined(__ANDROID__) || defined(PHUB_TINYMIX)
#include "adapt.h"
#include <algorithm>
#include <memory>
#include <stdexcept>
#include <sstream>
#include <tuple>
#define PCRE2_CODE_UNIT_WIDTH 8
#include "lts.inc"
#include "model.inc"
#include <pcre2.h>
using namespace std;
using S = string;
struct Fix {
  int offset;
  S phrase;
  tuple<double, int, S> rank;
};
using Pattern = unique_ptr<pcre2_code, decltype(&pcre2_code_free)>;
static vector<pair<S, Pattern>> rules;
static unordered_map<S, vector<Fix>> fixes;
static unordered_map<S, S> zero = {
    {"yi", "i"},     {"ya", "ia"},     {"ye", "ie"},    {"yao", "iao"},
    {"you", "iu"},   {"yan", "ian"},   {"yin", "in"},   {"yang", "iang"},
    {"ying", "ing"}, {"yong", "iong"}, {"yu", "v"},     {"yue", "ve"},
    {"yuan", "van"}, {"yun", "vn"},    {"wu", "u"},     {"wa", "ua"},
    {"wo", "uo"},    {"wai", "uai"},   {"wei", "ui"},   {"wan", "uan"},
    {"wen", "un"},   {"wang", "uang"}, {"weng", "ueng"}};
S body(S b) {
  static unordered_map<S, S> aliases = {
      {"ii", "i"},   {"iii", "i"},   {"n", "en"},   {"ng", "eng"},
      {"iou", "iu"}, {"uei", "ui"},  {"uen", "un"}, {"ü", "v"},
      {"üe", "ve"},  {"üan", "van"}, {"ün", "vn"}};
  auto it = aliases.find(b);
  return it == aliases.end() ? b : it->second;
}
static S reading(S i, S f) {
  if (f.empty())
    return "";
  S b = body(f.substr(0, f.size() - 1));
  if (i.empty()) {
    for (auto &v : zero)
      if (v.second == b)
        return v.first + f.back();
  }
  if ((i == "q" || i == "j" || i == "x") && b[0] == 'v')
    b[0] = 'u';
  return i + b + f.back();
}
void change(S p, S &i, S &f) {
  if (p.size() < 2)
    return;
  char tone = p.back();
  p.pop_back();
  if (zero.count(p)) {
    i = "";
    f = zero[p] + tone;
    return;
  }
  if (p == "ng" || p == "n") {
    i = "";
    f = S(p == "n" ? "en" : "eng") + tone;
    return;
  }
  if (p == "yo") {
    i = "";
    f = S("o") + tone;
    return;
  }
  size_t k = S("bpmfdtnlgkhjqxzcsryw").find(p[0]) != S::npos ? 1 : 0;
  if (k && p.size() > 1 && p[1] == 'h')
    k = 2;
  if (k >= p.size())
    return;
  i = p.substr(0, k);
  S b = body(p.substr(k));
  if ((i == "q" || i == "j" || i == "x") && b[0] == 'u')
    b[0] = 'v';
  f = b + tone;
}
void loadRules(const S &patterns, const S &frozen) {
  if (!rules.empty())
    return;
  decltype(rules) pending;
  decltype(fixes) staged;
  istringstream a(patterns), b(frozen);
  S line;
  while (getline(a, line)) {
    auto t = line.find('\t');
    int err;
    size_t off;
    auto p =
        pcre2_compile((PCRE2_SPTR)line.c_str() + t + 1, PCRE2_ZERO_TERMINATED,
                      PCRE2_UTF, &err, &off, nullptr);
    if (!p)
      throw runtime_error("Invalid Tiny Mix context rule");
    pending.emplace_back(line.substr(0, t), Pattern(p, pcre2_code_free));
  }
  int n = 0;
  while (getline(b, line)) {
    istringstream in(line);
    string stage, surface, old, phrase, next;
    int off, gain;
    double conf;
    in >> stage >> surface >> old >> off;
    in.get();
    getline(in, phrase, '\t');
    if (!(in >> conf >> gain >> next))
      throw runtime_error(line);
    staged[stage + surface + old].push_back({off, phrase, {conf, gain, next}});
    n++;
  }
  if (!n || pending.empty())
    throw runtime_error("rule count");
  rules.swap(pending);
  fixes.swap(staged);
}
Context::Context(const S &s) : sentence(s) {
  auto m = pcre2_match_data_create(20, nullptr);
  if (!m)
    throw bad_alloc();
  for (auto &r : rules) {
    size_t j = 0;
    int n;
    while ((n = pcre2_match(r.second.get(), (PCRE2_SPTR)s.data(), s.size(), j,
                            0, m, nullptr)) > 1) {
      auto v = pcre2_get_ovector_pointer(m);
      lex[v[2 * n - 2]] = r.first;
      if (v[1] <= j)
        break;
      j = v[1];
    }
  }
  pcre2_match_data_free(m);
}
void Context::apply(const S &w, vector<S> &ini, vector<S> &fin, bool surf) {
  size_t pos = 0;
  for (size_t k = 0; k < min(ini.size(), fin.size()) && pos < w.size();
       k++) {
    auto &i = ini[k], &f = fin[k];
    auto l = lex.find(pos);
    if (l != lex.end()) {
      change(l->second, i, f);
    } else {
      S old = reading(i, f), q = old;
      for (char stage = '0'; stage <= '3'; stage++) {
        auto r = fixes.find(S(1, stage) + (surf ? "1" : "0") + q);
        if (r == fixes.end())
          continue;
        tuple<double, int, S> best{};
        for (auto &v : r->second)
          if (pos >= v.offset &&
              sentence.compare(pos - v.offset, v.phrase.size(), v.phrase) == 0)
            best = max(best, v.rank);
        if (!get<2>(best).empty())
          q = get<2>(best);
      }
      if (old != q)
        change(q, i, f);
    }
    do {
      ++pos;
    } while (pos < sentence.size() && ((sentence[pos] & 192) == 128));
  }
}
S predict(const S &word) {
  static const unordered_map<S, S> m = {
      {"aa", "ɑ"}, {"ae", "æ"}, {"ah", "ʌ"}, {"ao", "ɔ"}, {"aw", "W"},
      {"ax", "ə"}, {"ay", "I"}, {"ch", "ʧ"}, {"dh", "ð"}, {"eh", "ɛ"},
      {"er", "ɚ"}, {"ey", "A"}, {"g", "ɡ"},  {"hh", "h"}, {"ih", "ɪ"},
      {"iy", "i"}, {"jh", "ʤ"}, {"ng", "ŋ"}, {"ow", "O"}, {"oy", "Y"},
      {"r", "ɹ"},  {"sh", "ʃ"}, {"th", "θ"}, {"uh", "ʊ"}, {"uw", "u"},
      {"zh", "ʒ"}, {"y", "j"}};
  S s = "000#" + word + "#000", ipa;
  bool stressed = false;
  for (size_t j = 4; j < word.size() + 4; j++) {
    if (s[j] < 'a' || s[j] > 'z')
      continue;
    S features = s.substr(j - 4, 4) + s.substr(j + 1, 4);
    int idx = cmu_lts_letter_index[s[j] - 'a'];
    for (int k = 0; k < 256; k++) {
      if (idx * 6 + 5 >= sizeof(cmu_lts_model))
        throw runtime_error("LTS bounds");
      auto p = &cmu_lts_model[idx * 6];
      if (p[0] == 255) {
        if (!p[1])
          break;
        istringstream in(cmu_lts_phone_table[p[1]]);
        S v;
        while (getline(in, v, '-')) {
          if (v.back() == '1') {
            ipa += stressed ? "ˌ" : "ˈ";
            stressed = true;
          }
          if (isdigit(v.back()))
            v.pop_back();
          ipa += m.count(v) ? m.at(v) : v;
        }
        break;
      }
      int t = features.at(p[0]) == p[1] ? 2 : 4;
      idx = p[t] + 256 * p[t + 1];
    }
  }
  return ipa;
}
#endif
