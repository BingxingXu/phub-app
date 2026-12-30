#include "roles.h"
#include "../packages.h"

#include <nlohmann/json.hpp>
#include <algorithm>
#include <set>

namespace phub::local {
namespace {
using Json = nlohmann::json;
// Invalid as a package ID. Pending choices participate in deletion and version
// invalidation, but are serialized under their original keys until reviewed.
constexpr char pendingRoles[] = "$pending";

void Validate(bool ok) {
  if (!ok) throw Failure{"invalid"};
}

bool ValidThread(const std::string& id) {
  return id.size() == 32 && id.find_first_not_of("0123456789abcdef") == std::string::npos;
}

// Retained experiences remain readable if a table leaves the installed catalog.
bool ValidGame(const std::string& value) {
  if (value.rfind("game:",0)!=0 || value.size()<37 || value.size()>102) return false;
  if (value.size()==37) return ValidThread(value.substr(5));
  const auto end=value.size()-33;
  if (end<=5 || value[end]!=':' || !ValidThread(value.substr(end+1))) return false;
  const auto app=value.substr(5,end-5);
  return app.front()!='-' && app.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789-")==app.npos;
}

// Callers provide UTF-8 from Win32 strict conversion or validated JSON.
size_t Prefix(const std::string& value, size_t count) {
  for (size_t i = 0; i < value.size(); ++i) {
    if ((value[i] & 0xc0) == 0x80) continue;
    if (!count) return i;
    --count;
  }
  return value.size();
}

std::string Clean(const std::string& input, size_t limit) {
  Validate(input.size() <= 4 * (limit + 2) && input.find('\0') == std::string::npos);
  size_t first = std::string::npos, end = 0;
  for (size_t i = 0; i < input.size();) {
    if (input.compare(i, 3, "　") == 0) i += 3;
    else if (input.compare(i, 2, "\xc2\xa0") == 0) i += 2;
    else if (static_cast<unsigned char>(input[i]) <= 32) ++i;
    else {
      if (first == std::string::npos) first = i;
      end = ++i;
    }
  }
  Validate(first != std::string::npos);
  auto value = input.substr(first, end - first);
  Validate(Prefix(value, limit) == value.size());
  return value;
}

void Fields(Role& role, const std::string& name, const std::string& persona, const std::string& greeting) {
  auto label = Clean(name, 64);
  Validate(label.find_first_of("\n\r\t") == std::string::npos);
  Validate(Prefix(greeting, 8000) == greeting.size() && greeting.find('\0') == std::string::npos);
  role.persona = persona.empty() ? role.original : Clean(persona, 2000);
  role.greeting = greeting;
  role.name = std::move(label);
}
}  // namespace

bool CardId(const std::string& id) {
  return !id.empty() && id.size() <= 80 && id != kBuiltin &&
         id.find_first_of("._-") != 0 &&
         id.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-") == std::string::npos;
}

Lexicon Lexicon::Read(const std::string& data) {
  if (data.empty()) return {};
  Validate(data.size() <= limit + 1 && (data.front() == '0' || data.front() == '1'));
  return {data.front() == '1', std::vector<uint8_t>(data.begin() + 1, data.end())};
}

void Lexicon::Update(const std::string& action, bool next, const std::vector<uint8_t>& bytes) {
  if (action == "set") enabled = next;
  else if (action == "remove") csv.clear();
  else if (action == "install") {
    Validate(!bytes.empty() && bytes.size() <= limit);
    csv = bytes;
  } else throw Failure{"invalid"};
}

std::string Lexicon::Write() const {
  std::string data(1, enabled ? '1' : '0');
  if (!csv.empty()) data.append(reinterpret_cast<const char*>(csv.data()), csv.size());
  return data;
}

std::string Role::Description() const {
  if (CardId(id)) return description;
  return id == kBuiltin ? "戴着企鹅帽的随身搭子，陪你看电影、玩游戏、聊日常。"
                        : persona.substr(0, Prefix(persona, 60));
}

static void ReadImages(Transcript& chat, const Json& record) {
  if (!record.contains("images")) return;
  chat.images = record.at("images").get<std::map<size_t, std::string>>();
  for (const auto& [index, id] : chat.images)
    Validate(index < chat.rows.size() && index % 2 == 0 && id.size() == 32 &&
             id.find_first_not_of("0123456789abcdef") == std::string::npos);
}

std::set<std::string> Guest::Images() const {
  std::set<std::string> ids;
  auto add = [&](const Transcript& chat) {
    for (const auto& entry : chat.images) ids.insert(entry.second);
  };
  for (const auto& role : roles_) {
    add(role.home);
    for (const auto& entry : role.threads) add(entry.second);
  }
  for (const auto& item : removed_) add(item.chat);
  return ids;
}

std::vector<Message> Transcript::Recent(size_t limit) const {
  Validate(limit > 0 && limit <= 200);
  std::vector<Message> result;
  for (size_t i = rows.size() > limit ? rows.size() - limit : 0; i < rows.size(); ++i)
    result.push_back({i % 2 ? "assistant" : "user", rows[i], images.count(i) ? images.at(i) : ""});
  return result;
}

const std::string& Transcript::Replay(const std::string& text) const {
  return StoredMessage("assistant", text);
}

const std::string& Transcript::StoredMessage(const std::string& author, const std::string& text) const {
  Validate(author == "assistant" || author == "user");
  Validate(!text.empty() && text.find_first_not_of(" \t\r\n") != std::string::npos &&
           text.find('\0') == std::string::npos);
  // Rows are always complete user/assistant pairs.
  const size_t first = rows.size() > 200 ? rows.size() - 200 : 0;
  for (size_t i = rows.size(); i > first; i -= 2) {
    const auto& message = rows[i - (author == "assistant" ? 1 : 2)];
    if (message == text) return message;
  }
  throw Failure{"invalid"};
}

std::string Guest::Narration(const std::string& id) const {
  auto it = roleVoices.find(id);
  return it == roleVoices.end() ? std::string() : it->second;
}
bool Guest::ValidNarration(const std::string& key) const {
  if (key.empty() || key == "LTVOX" || key == "TINY_FEMALE" || key == "TINY_MALE") return true;
  const auto colon = key.find(':');
  const auto mode = key.substr(0,colon);
  return mode == "NEUTTS" &&
         (colon == std::string::npos || voiceSamples.count(key.substr(colon+1)));
}

Guest Guest::Read(const std::string& document, bool legacy_voice) {
  Guest guest;
  Role builtin;
  builtin.id = kBuiltin;
  builtin.name = "小皮";
  builtin.voice = legacy_voice;
  guest.roles_.push_back(std::move(builtin));
  if (document.empty()) {
    guest.systemVoice = "LTVOX";
    return guest;
  }
  auto data = Json::parse(document);
  if (data.is_array()) {  // Original DPAPI archive held only XiaoPi's message pairs.
    auto& rows = guest.roles_.front().home.rows;
    rows = data.get<std::vector<std::string>>();
    Validate(rows.size() % 2 == 0);
    return guest;
  }
  guest.systemVoice = data.value("systemVoice", "");
  if (guest.systemVoice == "MALE") guest.systemVoice = "NEUTTS";
  if (data.contains("voiceSamples")) guest.voiceSamples = data.at("voiceSamples").get<std::map<std::string,std::string>>();
  for (const auto& item : guest.voiceSamples) {
    Validate(item.first.size() == 32 && item.first.find_first_not_of("0123456789abcdef") == std::string::npos &&
             !item.second.empty() && item.second.size() <= 96);
  }
  const auto& voice = guest.systemVoice;
  Validate(guest.ValidNarration(voice) ||
           (voice.size() == 64 && voice.find_first_not_of("0123456789abcdef") == std::string::npos));
  if (data.contains("roleVoices")) guest.roleVoices = data.at("roleVoices").get<std::map<std::string,std::string>>();
  for (auto& entry : guest.roleVoices) {
    if (entry.second == "MALE") entry.second = "NEUTTS";
    Validate(guest.ValidNarration(entry.second));
  }
  if (data.contains("experiences")) {
    const auto& entries = data.at("experiences");
    Validate(entries.is_array());
    std::set<std::string> seen;
    for (const auto& item : entries) {
      Experience entry{item.at("id").get<std::string>(),item.at("game").get<std::string>(),
          item.at("role").get<std::string>(),Clean(item.at("text").get<std::string>(),120),
          item.at("approved").get<bool>()};
      Validate(ValidThread(entry.id) && seen.insert(entry.id).second &&
               ValidGame(entry.game));
      guest.experiences.push_back(std::move(entry));
    }
  }
  if (data.contains("avatars")) {
    const auto& models = data.at("avatars");
    Validate(models.is_object());
    for (auto it = models.begin(); it != models.end(); ++it) {
      auto& model = guest.models[it.key()];
      model.key = it->at("key").get<std::string>();
      model.scale = it->at("scale").get<double>();
      model.motion = it->at("motion").get<double>();
      model.live = it->at("live").get<bool>();
      model.position = it->at("position").get<std::vector<double>>();
      const auto& p = model.position;
      Validate((it.key() == kBuiltin ? model.key == "builtin" : ValidThread(model.key)) &&
               model.scale >= .55 && model.scale <= 1.65 && model.motion >= .25 && model.motion <= 1 &&
               (p.empty() || (p.size()==4 && p[0]>=0 && p[0]<=1 && p[1]>=0 && p[1]<=1 &&
                              p[2]>=.55 && p[2]<=1.65 && (p[3]==0 || p[3]==1))));
    }
  }
  guest.localModel = data.value("localModel", "");
  Validate(guest.localModel.size() <= 64);
  guest.cloudModel = data.value("cloudModel", "");
  Validate(guest.cloudModel.size() <= 512);
  guest.engine = data.value("engine", "local");
  Validate(guest.engine == "local" || guest.engine == "cloud" || guest.engine == "custom");
  const auto& roles = data.at("roles");
  const auto& version = data.at("version");
  std::set<std::string> ids;
  Validate((version == 2 || version == 3 || version == 4 || version == 5) && roles.is_array() && !roles.empty() &&
           roles.size() <= kMaxCustomRoles + 1 + (version == 5 ? 1000 : 0));
  for (size_t i = 0; i < roles.size(); ++i) {
    const auto& source = roles.at(i);
    const auto id = source.at("id").get<std::string>();
    if (!i) Validate(id == kBuiltin);
    else if (version == 5 && CardId(id)) {
      Card card;
      card.id = id;
      card.name = source.at("name").get<std::string>();
      card.persona = source.at("persona").get<std::string>();
      card.description = source.at("description").get<std::string>();
      card.greeting = source.value("greeting", "");
      card.portrait = source.value("portraitHash", "");
      card.voice_hash = source.value("voiceHash", "");
      card.tags = source.at("tags").get<std::vector<std::string>>();
      const auto count = guest.roles_.size();
      guest.InstallCard(card);
      Validate(guest.roles_.size() == count + 1);
      guest.roles_.back().original = source.value("original", card.persona);
    }
    else guest.Create(id, source.at("name").get<std::string>(), source.at("persona").get<std::string>(),
                      source.value("greeting", ""));
    auto& role = guest.roles_.back();
    if (source.contains("seatVersion")) {
      auto seat = source.at("sevenSeat").get<std::string>();
      auto token = source.at("seatVersion").get<std::string>();
      Validate(i && ValidSeat(seat) && ValidThread(token));
      auto& pending = guest.RolesFor(pendingRoles).seats;
      for (const auto& entry : pending)
        Validate(entry.second.first != seat && entry.second.second != token);
      pending[id] = {seat,token};
    }
    if (i && source.contains("photo")) guest.SetPhoto(id, source.at("photo").get<std::string>());
    role.voice = source.at("voice").get<bool>();
    role.revision = source.at("revision").get<uint64_t>();
    role.home.rows = source.at("rows").get<std::vector<std::string>>();
    ReadImages(role.home, source);
    Validate(role.home.rows.size() % 2 == 0);
    if (version == 2) {
      role.home.revision = role.profile_revision = role.revision;
      continue;
    }
    role.profile_revision = source.at("profileRevision").get<uint64_t>();
    role.home.revision = source.at("homeRevision").get<uint64_t>();
    role.home.updated_at = source.at("updatedAt").get<int64_t>();
    const auto& threads = source.at("threads");
    Validate(threads.is_array() && role.profile_revision <= role.revision &&
             role.home.revision <= role.revision && role.home.updated_at >= 0);
    for (const auto& item : threads) {
      auto handle = item.at("id").get<std::string>();
      Validate(ValidThread(handle) && ids.insert(handle).second);
      auto& chat = role.threads[handle];
      chat.rows = item.at("rows").get<std::vector<std::string>>();
      chat.updated_at = item.at("updatedAt").get<int64_t>();
      chat.revision = item.at("revision").get<uint64_t>();
      ReadImages(chat, item);
      Validate(!chat.rows.empty() && chat.rows.size() % 2 == 0 &&
               chat.updated_at > 0 && chat.revision <= role.revision);
    }
  }
  if (version == 4 || version == 5) {
    const auto& removed = data.at("removed");
    Validate(removed.is_array());
    std::set<std::pair<std::string, std::string>> seen;
    for (const auto& item : removed) {
      Target target{item.at("role").get<std::string>(), item.at("thread").get<std::string>()};
      Validate(((target.role.substr(0, 6) == "local:" && ValidThread(target.role.substr(6))) ||
                (version == 5 && CardId(target.role))) &&
               (target.thread.empty() || (ValidThread(target.thread) && ids.insert(target.thread).second)) &&
               seen.emplace(target.role, target.thread).second);
      for (const auto& role : guest.roles_) Validate(role.id != target.role);
      Transcript chat{item.at("rows").get<std::vector<std::string>>(),
                      item.at("updatedAt").get<int64_t>(), item.at("revision").get<uint64_t>()};
      ReadImages(chat, item);
      Validate(!chat.rows.empty() && chat.rows.size() % 2 == 0 && chat.updated_at >= 0);
      guest.removed_.push_back({target, Clean(item.at("name").get<std::string>(), 120), std::move(chat)});
    }
  }
  if (version == 5 && data.contains("retained")) {
    for (const auto& item : data.at("retained")) {
      auto id = item.at("id").get<std::string>();
      Validate(CardId(id));
      for (const auto& role : guest.roles_) Validate(role.id != id);
      auto& card = guest.retained_[id];
      card.name = Clean(item.at("name").get<std::string>(), 120);
      card.photo = item.value("photo", "");
      card.persona = item.at("persona").get<std::string>();
      card.greeting = item.at("greeting").get<std::string>();
      Validate(card.persona.size() <= 32000 && card.greeting.size() <= 32000);
    }
  }
  if (data.contains("appRoles")) {
    const auto& apps = data.at("appRoles");
    Validate(apps.is_object() && apps.size() <= 256);
    for (const auto& [app,settings] : apps.items()) {
      Validate(!app.empty() && app.size() <= 128 && app.find_first_not_of(
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-.") == app.npos && settings.is_object());
      auto& prefs = guest.RolesFor(app);
      prefs.companion = guest.Get(settings.value("companion",std::string(kBuiltin))).id;
      if (!settings.contains("seats")) continue;
      const auto& seats = settings.at("seats");
      Validate(seats.is_object());
      std::set<std::string> occupied, versions;
      for (const auto& [id,binding] : seats.items()) {
        Validate(guest.Get(id).id != kBuiltin && binding.is_object());
        auto seat = binding.at("seat").get<std::string>();
        auto version = binding.at("version").get<std::string>();
        Validate(ValidSeat(seat) && ValidThread(version) && occupied.insert(seat).second && versions.insert(version).second);
        prefs.seats[id] = {seat,version};
      }
    }
  }
  if (data.contains("iceRole")) {
    const std::string app = packages::legacyCompanionID;
    if (!guest.appRoles.count(app)) {
      for (const auto& role : guest.Roles())
        if (role.id == data.at("iceRole"))
          guest.RolesFor(app.empty() ? pendingRoles : app).companion = role.id;
    }
  }
  const auto* table = packages::Table(packages::legacyTableID);
  if (table && guest.appRoles.count(pendingRoles)) {
    auto& pending = guest.RolesFor(pendingRoles).seats;
    auto& seats = guest.RolesFor(table->app.id).seats;
    for (auto it=pending.begin();it!=pending.end();) {
      const auto& id = it->first;
      const auto& binding = it->second;
      if (!seats.count(id)) {
        const auto conflict = [&](const auto& pair) {
          return pair.second.first==binding.first || pair.second.second==binding.second;
        };
        if (std::find(table->seats.begin(),table->seats.end(),binding.first)==table->seats.end() ||
            std::any_of(seats.begin(),seats.end(),conflict)) {
          ++it;
          continue;
        }
        seats.emplace(id,binding);
      }
      it = pending.erase(it);
    }
  }
  return guest;
}

std::string Guest::Write() const {
  auto list = Json::array();
  bool catalog = false;
  for (const auto& role : roles_) {
    auto threads = Json::array();
    for (const auto& [handle, chat] : role.threads) {
      threads.push_back({{"id", handle}, {"rows", chat.rows}, {"images", chat.images}, {"updatedAt", chat.updated_at},
                         {"revision", chat.revision}});
    }
    list.push_back({{"id", role.id}, {"name", role.name}, {"persona", role.persona},
                    {"voice", role.voice}, {"revision", role.revision},
                    {"profileRevision", role.profile_revision}, {"rows", role.home.rows}, {"images", role.home.images},
                    {"homeRevision", role.home.revision}, {"updatedAt", role.home.updated_at},
                    {"threads", std::move(threads)}});
    const auto& pending = RolesFor(pendingRoles).seats;
    if (auto it = pending.find(role.id); it != pending.end()) {
      list.back()["sevenSeat"] = it->second.first;
      list.back()["seatVersion"] = it->second.second;
    }
    if (!role.photo.empty()) list.back()["photo"] = role.photo;
    if (!role.greeting.empty()) list.back()["greeting"] = role.greeting;
    if (CardId(role.id)) {
      catalog = true;
      list.back()["original"] = role.original;
      list.back()["description"] = role.description;
      list.back()["portraitHash"] = role.portrait;
      list.back()["voiceHash"] = role.voice_hash;
      list.back()["tags"] = role.tags;
    }
  }
  Json data{{"version", 3}, {"roles", std::move(list)}};
  for (const auto& [id,model] : models) {
    data["avatars"][id] = {{"key",model.key},{"scale",model.scale},{"motion",model.motion},
                            {"live",model.live},{"position",model.position}};
  }
  for (const auto& item : experiences)
    data["experiences"].push_back({{"id",item.id},{"game",item.game},{"role",item.role},
                                   {"text",item.text},{"approved",item.approved}});
  for (const auto& [app,prefs] : appRoles) {
    if (app == pendingRoles) {
      if (prefs.companion != kBuiltin) data["iceRole"] = prefs.companion;
      continue;
    }
    if (prefs.companion != kBuiltin) data["appRoles"][app]["companion"] = prefs.companion;
    for (const auto& [id,binding] : prefs.seats)
      data["appRoles"][app]["seats"][id] = {{"seat",binding.first},{"version",binding.second}};
  }
  if (!roleVoices.empty()) data["roleVoices"] = roleVoices;
  if (!voiceSamples.empty()) data["voiceSamples"] = voiceSamples;
  if (!systemVoice.empty()) data["systemVoice"] = systemVoice;
  if (!localModel.empty()) data["localModel"] = localModel;
  if (!cloudModel.empty()) data["cloudModel"] = cloudModel;
  if (engine != "local") data["engine"] = engine;
  if (!removed_.empty()) {
    data["version"] = 4;
    for (const auto& item : removed_) {
      catalog = catalog || CardId(item.target.role);
      data["removed"].push_back({{"role", item.target.role}, {"thread", item.target.thread},
        {"name", item.name}, {"rows", item.chat.rows}, {"images", item.chat.images}, {"updatedAt", item.chat.updated_at},
        {"revision", item.chat.revision}});
    }
  }
  for (const auto& [id, card] : retained_) {
    catalog = true;
    data["retained"].push_back({{"id", id}, {"name", card.name}, {"persona", card.persona},
                                {"greeting", card.greeting}, {"photo", card.photo}});
  }
  if (catalog) {
    data["version"] = 5;
    if (removed_.empty()) data["removed"] = Json::array();
  }
  return data.dump();
}

const Role& Guest::Get(const std::string& id) const {
  for (const auto& role : roles_) if (role.id == id) return role;
  throw Failure{"invalid"};
}

Role& Guest::Find(const std::string& id) {
  for (auto& role : roles_) if (role.id == id) return role;
  throw Failure{"invalid"};
}

Role& Guest::Check(const std::string& id, uint64_t revision) {
  auto& role = Find(id);
  if (role.revision != revision) throw Failure{"busy"};
  return role;
}

void Guest::InstallCard(const Card& card) {
  Validate(CardId(card.id));
  size_t count = 0;
  for (const auto& role : roles_) {
    if (role.id == card.id) return;
    if (CardId(role.id)) ++count;
  }
  Validate(count < 1000 && card.tags.size() <= 80 && card.persona.size() <= 32000 &&
           card.description.size() <= 32000 && card.greeting.size() <= 32000);
  Role role;
  role.id = card.id;
  role.name = Clean(card.name, 120);
  role.description = card.description;
  role.persona = card.persona.empty() ? card.description : card.persona;
  role.tags = card.tags;
  role.greeting = card.greeting;
  role.portrait = card.portrait;
  role.voice_hash = card.voice_hash;
  role.original = role.persona;
  auto saved = retained_.find(card.id);
  if (saved != retained_.end()) {
    role.name = saved->second.name;
    role.photo = saved->second.photo;
    role.persona = saved->second.persona;
    role.greeting = saved->second.greeting;
    retained_.erase(saved);
  }
  for (auto it = removed_.begin(); it != removed_.end();) {
    if (it->target.role != card.id) { ++it; continue; }
    role.revision = std::max(role.revision, it->chat.revision);
    if (it->target.thread.empty()) role.home = it->chat;
    else role.threads.emplace(it->target.thread, it->chat);
    it = removed_.erase(it);
  }
  role.profile_revision = ++role.revision;
  roles_.push_back(std::move(role));
}

void Guest::Create(const std::string& id, const std::string& name, const std::string& persona, const std::string& greeting) {
  size_t count = 0;
  for (const auto& role : roles_) if (role.id.compare(0, 6, "local:") == 0) ++count;
  if (count >= kMaxCustomRoles) throw Failure{"unavailable"};
  Validate(id.size() == 38 && id.compare(0, 6, "local:") == 0 &&
           id.find_first_not_of("0123456789abcdef", 6) == std::string::npos);
  for (const auto& role : roles_) Validate(role.id != id);
  for (const auto& item : removed_) Validate(item.target.role != id);
  Role next;
  next.id = id;
  Fields(next, name, persona, greeting);
  roles_.push_back(std::move(next));
}

void Guest::Edit(const std::string& id, uint64_t revision, const std::string& name,
                 const std::string& persona, const std::string& greeting) {
  Validate(id != kBuiltin);
  auto& role = Check(id, revision);
  Fields(role, name, persona, greeting);
  role.profile_revision = ++role.revision;
}

void Guest::AddExperience(Experience item) {
  Validate(Get(item.role).id != kBuiltin && ValidThread(item.id) &&
           ValidGame(item.game));
  item.text = Clean(item.text,120);
  experiences.insert(experiences.begin(),std::move(item));
}

std::string Guest::ChatScene(const std::string& id, const std::string& scene) const {
  std::string result = scene;
  int used = 0;
  for (const auto& item : experiences) {
    if (item.role != id || !item.approved) continue;
    auto next = result + (used ? "\n" : "\n已确认的游戏经历（仅供回忆）：\n") + item.text;
    if (Prefix(next,2000) != next.size()) break;
    result = std::move(next);
    if (++used == 3) break;
  }
  return result;
}

void Guest::Remove(const std::string& id, uint64_t revision) {
  Validate(id != kBuiltin);
  auto& role = Check(id, revision);
  for (auto& entry : appRoles) {
    if (entry.second.companion == id) entry.second.companion = kBuiltin;
    entry.second.seats.erase(id);
  }
  roles_.erase(roles_.begin() + (&role - roles_.data()));
}

void Guest::ArchiveRole(const std::string& id, uint64_t revision, bool reset) {
  Validate(id != kBuiltin);
  const auto& role = Check(id, revision);
  if (reset || !CardId(id)) { roleVoices.erase(id); models.erase(id); }
  if (!reset && CardId(id)) {
    auto& saved = retained_[id];
    saved.name = role.name;
    saved.photo = role.photo;
    saved.persona = role.persona;
    saved.greeting = role.greeting;
  }
  if (!role.home.rows.empty()) removed_.push_back({{id, {}}, role.name, role.home});
  for (const auto& [handle, chat] : role.threads) removed_.push_back({{id, handle}, role.name, chat});
  Remove(id, revision);
}

std::vector<std::pair<Archive, Preview>> Guest::Archives() const {
  std::vector<std::pair<Archive, Preview>> result;
  for (const auto& row : Conversations()) {
    const auto& role = Get(row.target.role);
    result.push_back({{row.target, role.name, History(row.target, {}).revision, false}, row});
  }
  for (const auto& item : removed_) {
    const auto& text = item.chat.rows.back();
    result.push_back({{item.target, item.name, item.chat.revision, true},
                      {item.target, text.substr(0, Prefix(text, 160)), item.chat.updated_at}});
  }
  std::stable_sort(result.begin(), result.end(), [](const auto& a, const auto& b) {
    return a.second.updated_at > b.second.updated_at;
  });
  return result;
}

void Guest::ChangeArchive(const Archive& source, const Target& destination) {
  auto it = std::find_if(removed_.begin(), removed_.end(), [&](const Removed& item) {
    return item.target == source.target;
  });
  Validate(source.removed == (it != removed_.end()));
  const auto& chat = source.removed ? it->chat : History(source.target, {});
  Validate(chat.revision == source.revision && !chat.rows.empty());
  if (destination.role.empty()) {
    Validate(source.removed && destination.thread.empty());
  } else {
    Validate(destination.role != source.target.role && ValidThread(destination.thread));
    for (const auto& role : roles_) Validate(!role.threads.count(destination.thread));
    for (const auto& item : removed_) Validate(item.target.thread != destination.thread);
    auto& role = Find(destination.role);
    auto& moved = role.threads[destination.thread];
    moved = chat;
    moved.revision = ++role.revision;
    moved.updated_at = std::max<int64_t>(1, moved.updated_at);
  }
  if (source.removed) removed_.erase(it);
  else Clear(source.target);
}

void Guest::SetPhoto(const std::string& id, const std::string& photo) {
  Validate(id != kBuiltin && photo.size() <= 256 * 1024 + 24 &&
           (photo.empty() || photo.rfind("data:image/jpeg;base64,", 0) == 0));
  Find(id).photo = photo;
}

void Guest::SetVoice(const std::string& id, bool enabled) {
  Find(id).voice = enabled;
}

std::string Drafts::NewThread(const Guest& guest, const std::string& role,
                              const std::string& candidate) {
  guest.Get(role);
  const auto existing = handles_.find(role);
  if (existing != handles_.end()) return existing->second;
  Validate(ValidThread(candidate));
  for (const auto& entry : handles_) Validate(entry.second != candidate);
  for (const auto& card : guest.Roles()) Validate(!card.threads.count(candidate));
  handles_.emplace(role, candidate);
  return candidate;
}

bool Drafts::Contains(const Target& target) const {
  const auto it = handles_.find(target.role);
  return it != handles_.end() && it->second == target.thread;
}

void Drafts::Forget(const Target& target) {
  if (Contains(target)) handles_.erase(target.role);
}

void Drafts::Prune(const Guest& guest) {
  const auto& roles = guest.Roles();
  for (auto it = handles_.begin(); it != handles_.end();) {
    if (std::none_of(roles.begin(), roles.end(), [&](const Role& r) { return r.id == it->first; }))
      it = handles_.erase(it);
    else
      ++it;
  }
}

std::vector<Preview> Guest::Conversations() const {
  std::vector<Preview> result;
  for (const auto& role : roles_) {
    auto add = [&](const std::string& handle, const Transcript& chat) {
      if (chat.rows.empty()) return;
      const auto& text = chat.rows.back();
      result.push_back({{role.id, handle}, text.substr(0, Prefix(text, 160)), chat.updated_at});
    };
    add({}, role.home);
    for (const auto& [handle, chat] : role.threads) add(handle, chat);
  }
  std::stable_sort(result.begin(), result.end(), [](const Preview& a, const Preview& b) {
    return a.updated_at > b.updated_at;
  });
  return result;
}

const Transcript& Guest::History(const Target& target, const Drafts& drafts) const {
  const auto& role = Get(target.role);
  if (target.thread.empty()) return role.home;
  const auto it = role.threads.find(target.thread);
  if (it != role.threads.end()) return it->second;
  Validate(drafts.Contains(target));
  static const Transcript empty{};
  return empty;
}

void Guest::Clear(const Target& target) {
  auto& role = Find(target.role);
  if (target.thread.empty()) {
    role.home = {};
    role.home.revision = ++role.revision;
  } else {
    Validate(role.threads.erase(target.thread) == 1);
    ++role.revision;
  }
}

void Guest::Append(const Target& target, const Drafts& drafts, uint64_t revision,
                   const std::string& prompt, const std::string& answer, int64_t now,
                   const std::string& image) {
  auto& role = Find(target.role);
  const auto& previous = History(target, drafts);
  // A different conversation may have advanced the role counter. Only profile
  // changes or newer messages in this exact conversation invalidate this turn.
  if (revision > role.revision || role.profile_revision > revision || previous.revision > revision)
    throw Failure{"busy"};
  Validate(now > 0 && !prompt.empty() && !answer.empty());
  auto& chat = target.thread.empty() ? role.home : role.threads[target.thread];
  if (!image.empty()) chat.images.emplace(chat.rows.size(), image);
  chat.rows.push_back(prompt);
  chat.rows.push_back(answer);
  while (!chat.images.empty() && chat.images.begin()->first + 200 < chat.rows.size())
    chat.images.erase(chat.images.begin());
  chat.updated_at = now;
  chat.revision = ++role.revision;
}
}  // namespace phub::local
