#include "host_core.h"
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

bool ValidToken(const std::string& id) {
  return id.size() == 32 && id.find_first_not_of("0123456789abcdef") == std::string::npos;
}

// Retained experiences remain readable if a table leaves the installed catalog.
bool ValidGame(const std::string& value) {
  if (value.rfind("game:",0)!=0 || value.size()<37 || value.size()>102) return false;
  if (value.size()==37) return ValidToken(value.substr(5));
  const auto end=value.size()-33;
  if (end<=5 || value[end]!=':' || !ValidToken(value.substr(end+1))) return false;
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
  const auto edit = HostCore("roleSave",{{"name",name},{"prompt",persona},{"original",role.EditorDefault()},
                                        {"greeting",greeting},{"scenario",""}});
  role.persona = edit.at("prompt").get<std::string>();
  role.greeting = edit.at("greeting").get<std::string>();
  role.name = edit.at("name").get<std::string>();
}
}  // namespace

bool CardId(const std::string& id) {
  return !id.empty() && id.size() <= 80 && id != kBuiltin &&
         id.find_first_of("._-") != 0 &&
         id.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._-") == std::string::npos;
}

CompanionAccess CompanionAccess::Read(const std::string& owner,const std::string& data) {
  if (data.empty()) return {owner,{},true};
  Validate(data.size()==33 && (data.front()=='0' || data.front()=='1') && ValidToken(data.substr(1)));
  return {owner,data.substr(1),data.front()=='1'};
}

std::string CompanionAccess::Write() const {
  Validate(ValidToken(revision));
  return (allowed ? "1" : "0") + revision;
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

Guest Guest::Read(const std::string& document) {
  Guest guest;
  Role builtin;
  builtin.id = kBuiltin;
  builtin.name = "小皮";
  guest.roles_.push_back(std::move(builtin));
  if (document.empty()) {
    guest.systemVoice = "LTVOX";
    return guest;
  }
  auto data = Json::parse(document);
  Validate(data.is_object() && data.value("version", 0) == 1);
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
      Validate(ValidToken(entry.id) && seen.insert(entry.id).second &&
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
      Validate((it.key() == kBuiltin ? model.key == "builtin" : ValidToken(model.key)) &&
               model.scale >= .55 && model.scale <= 1.65 && model.motion >= .25 && model.motion <= 1 &&
               (p.empty() || (p.size()==4 && p[0]>=0 && p[0]<=1 && p[1]>=0 && p[1]<=1 &&
                              p[2]>=.55 && p[2]<=1.65 && (p[3]==0 || p[3]==1))));
    }
  }
  guest.localModel = data.value("localModel", "");
  Validate(guest.localModel.size() <= 64);
  guest.cloudModel = data.value("cloudModel", "");
  guest.catalogDefault = data.value("catalogDefault", "");
  guest.catalogUpdated = data.value("catalogUpdated", int64_t{0});
  Validate(guest.cloudModel.size() <= 512 && guest.catalogDefault.size() <= 512);
  guest.engine = data.value("engine", "local");
  Validate(guest.engine == "local" || guest.engine == "cloud" || guest.engine == "custom");
  const auto& roles = data.at("roles");
  Validate(roles.is_array() && !roles.empty() && roles.size() <= kMaxCustomRoles + 1001);
  for (size_t i = 0; i < roles.size(); ++i) {
    const auto& source = roles.at(i);
    const auto id = source.at("id").get<std::string>();
    if (!i) Validate(id == kBuiltin);
    else if (CardId(id)) {
      Card card;
      card.id = id;
      card.name = source.at("name").get<std::string>();
      card.persona = source.at("persona").get<std::string>();
      card.description = source.at("description").get<std::string>();
      card.greeting = source.value("greeting", "");
      card.scenario = source.value("scenario", "");
      card.portrait = source.value("portraitHash", "");
      card.voice_hash = source.value("voiceHash", "");
      card.tags = source.at("tags").get<std::vector<std::string>>();
      // Reopening storage must not re-apply a market update to a saved edit.
      guest.AppendMarketRow(card);
      guest.roles_.back().catalogName = source.value("catalogName", "");
      guest.roles_.back().catalogGreeting = source.value("catalogGreeting", "");
      guest.roles_.back().original = source.value("original", card.persona);
      Validate(guest.roles_.back().original.size() <= 32000);
    }
    else guest.Create(id, source.at("name").get<std::string>(), source.at("persona").get<std::string>(),
                      source.value("greeting", ""));
    auto& role = guest.roles_.back();
    if (i && source.contains("scenarioEdit")) guest.SetScenario(id,source.at("scenarioEdit").get<std::string>());
    if (source.contains("seatVersion")) {
      auto seat = source.at("sevenSeat").get<std::string>();
      auto token = source.at("seatVersion").get<std::string>();
      Validate(i && ValidSeat(seat) && ValidToken(token));
      auto& pending = guest.RolesFor(pendingRoles).seats;
      for (const auto& entry : pending)
        Validate(entry.second.first != seat && entry.second.second != token);
      pending[id] = {seat,token};
    }
    if (i && source.contains("photo")) guest.SetPhoto(id, source.at("photo").get<std::string>());
    role.voice = source.at("voice").get<bool>();
    role.revision = source.at("revision").get<uint64_t>();
  }
  if (data.contains("retained")) {
    for (const auto& item : data.at("retained")) {
      auto id = item.at("id").get<std::string>();
      Validate(CardId(id));
      for (const auto& role : guest.roles_) Validate(role.id != id);
      auto& card = guest.retained_[id];
      card.name = Clean(item.at("name").get<std::string>(), 120);
      card.photo = item.value("photo", "");
      card.persona = item.at("persona").get<std::string>();
      card.catalogName = item.value("catalogName", "");
      card.catalogGreeting = item.value("catalogGreeting", "");
      card.greeting = item.at("greeting").get<std::string>();
      card.scenario = item.value("scenarioEdit", "");
      Validate(card.persona.size() <= 32000 && card.greeting.size() <= 32000 && card.scenario.size() <= 8000);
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
        Validate(ValidSeat(seat) && ValidToken(version) && occupied.insert(seat).second && versions.insert(version).second);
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
  for (const auto& role : roles_) {
    list.push_back({{"id", role.id}, {"name", role.name}, {"persona", role.persona},
                    {"voice", role.voice}, {"revision", role.revision}});
    const auto& pending = RolesFor(pendingRoles).seats;
    if (auto it = pending.find(role.id); it != pending.end()) {
      list.back()["sevenSeat"] = it->second.first;
      list.back()["seatVersion"] = it->second.second;
    }
    if (!role.photo.empty()) list.back()["photo"] = role.photo;
    if (!role.greeting.empty()) list.back()["greeting"] = role.greeting;
    if (!role.scenario.empty()) list.back()["scenario"] = role.scenario;
    if (!role.scenarioEdit.empty()) list.back()["scenarioEdit"] = role.scenarioEdit;
    if (CardId(role.id)) {
      list.back()["original"] = role.original;
      list.back()["catalogName"] = role.catalogName;
      list.back()["catalogGreeting"] = role.catalogGreeting;
      list.back()["description"] = role.description;
      list.back()["portraitHash"] = role.portrait;
      list.back()["voiceHash"] = role.voice_hash;
      list.back()["tags"] = role.tags;
    }
  }
  Json data{{"version", 1}, {"roles", std::move(list)}};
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
  if (!catalogDefault.empty()) {
    data["catalogDefault"] = catalogDefault;
    data["catalogUpdated"] = catalogUpdated;
  }
  if (engine != "local") data["engine"] = engine;
  for (const auto& [id, card] : retained_) {
    data["retained"].push_back({{"id", id}, {"name", card.name}, {"persona", card.persona},
                                {"greeting", card.greeting}, {"photo", card.photo}, {"scenarioEdit", card.scenario},
                                {"catalogName",card.catalogName},{"catalogGreeting",card.catalogGreeting}});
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

void Guest::AppendMarketRow(const Card& card) {
  Validate(CardId(card.id));
  size_t count = 0;
  for (const auto& role : roles_) {
    Validate(role.id != card.id);
    if (CardId(role.id)) ++count;
  }
  Validate(count < 1000 && card.tags.size() <= 80 && card.persona.size() <= 32000 &&
           card.description.size() <= 32000 && card.greeting.size() <= 32000 && card.scenario.size() <= 32000);
  Role role;
  role.id = card.id;
  role.name = Clean(card.name,120);
  role.description = card.description;
  role.original = card.persona;
  role.persona = role.EditorDefault();
  role.scenario = card.scenario;
  role.tags = card.tags;
  role.greeting = card.greeting;
  role.portrait = card.portrait;
  role.voice_hash = card.voice_hash;
  roles_.push_back(std::move(role));
}

void Guest::InstallCard(const Card& card) {
  Validate(CardId(card.id));
  for (const auto& role : roles_) if (role.id == card.id) return;
  auto saved = retained_.find(card.id);
  nlohmann::json request{{"card",{{"name",card.name},{"persona",card.persona},
      {"description",card.description},{"greeting",card.greeting}}}};
  if (saved != retained_.end()) {
    const auto& old = saved->second;
    if (!old.catalogName.empty())
      request["baseline"] = {{"name",old.catalogName},{"greeting",old.catalogGreeting}};
    request["previous"] = {{"name",old.name},{"greeting",old.greeting},
                           {"promptEdit",old.persona},{"scenarioEdit",old.scenario}};
  }
  const auto fields = HostCore("roleInstall",std::move(request));
  AppendMarketRow(card);
  auto& role = roles_.back();
  role.catalogName = card.name;
  role.catalogGreeting = card.greeting;
  role.name = fields.at("name").get<std::string>();
  role.persona = fields.at("persona").get<std::string>();
  role.greeting = fields.at("greeting").get<std::string>();
  role.scenarioEdit = fields.at("scenarioEdit").get<std::string>();
  if (saved != retained_.end()) {
    role.photo = saved->second.photo;
    retained_.erase(saved);
  }
  ++role.revision;
}

void Guest::Create(const std::string& id, const std::string& name, const std::string& persona, const std::string& greeting) {
  size_t count = 0;
  for (const auto& role : roles_) if (role.id.compare(0, 6, "local:") == 0) ++count;
  if (count >= kMaxCustomRoles) throw Failure{"unavailable"};
  Validate(id.size() == 38 && id.compare(0, 6, "local:") == 0 &&
           id.find_first_not_of("0123456789abcdef", 6) == std::string::npos);
  for (const auto& role : roles_) Validate(role.id != id);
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
  ++role.revision;
}

void Guest::AddExperience(Experience item) {
  Validate(Get(item.role).id != kBuiltin && ValidToken(item.id) &&
           ValidGame(item.game));
  item.text = Clean(item.text,120);
  experiences.insert(experiences.begin(),std::move(item));
}

std::vector<std::string> Guest::ApprovedMemories(const std::string& id) const {
  std::vector<std::string> lines;
  for (const auto& item : experiences) {
    if (item.role == id && item.approved) lines.push_back(item.text);
    if (lines.size() == 32) break;  // Rig applies the final prompt budget.
  }
  return lines;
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
  const auto plan = HostCore("roleRemove",{{"id",id},{"reset",reset}});
  if (!plan.at("retain").get<bool>()) { roleVoices.erase(id); models.erase(id); }
  else {
    auto& saved = retained_[id];
    saved.catalogName = role.catalogName;
    saved.catalogGreeting = role.catalogGreeting;
    saved.name = role.name;
    saved.photo = role.photo;
    saved.persona = role.Prompt();
    saved.scenario = role.scenarioEdit;
    saved.greeting = role.greeting;
  }
  Remove(id, revision);
}

void Guest::SetScenario(const std::string& id, const std::string& value) {
  Validate(id != kBuiltin);
  auto& role = Find(id);
  role.scenarioEdit = value.empty() || value == role.scenario ? std::string() : Clean(value, 2000);
}

void Guest::SetPhoto(const std::string& id, const std::string& photo) {
  Validate(id != kBuiltin && photo.size() <= 256 * 1024 + 24 &&
           (photo.empty() || photo.rfind("data:image/jpeg;base64,", 0) == 0));
  Find(id).photo = photo;
}

void Guest::SetVoice(const std::string& id, bool enabled) {
  Find(id).voice = enabled;
}

}  // namespace phub::local
