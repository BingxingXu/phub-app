#pragma once

#include "turn.h"
#include <cstdint>
#include <map>
#include <set>

namespace phub::local {
struct Failure { const char* code; };
inline constexpr char kBuiltin[] = "phub.builtin.xiaopi";
inline constexpr size_t kMaxCustomRoles = 32;

// A preference permits asking the user. It never grants a role, a seat
// or a model call. Every transition invalidates previous approvals.
struct CompanionAccess {
  std::string owner, revision;
  bool allowed = true;
  static CompanionAccess Read(const std::string& owner,const std::string& data);
  std::string Write() const;
  bool Matches(const CompanionAccess& current) const {
    return allowed && current.allowed && owner==current.owner && revision==current.revision;
  }
};

struct Lexicon {
  static constexpr size_t limit = 2 * 1024 * 1024;
  bool enabled = false;
  std::vector<uint8_t> csv;
  static Lexicon Read(const std::string& data);
  void Update(const std::string& action, bool next, const std::vector<uint8_t>& bytes);
  std::string Write() const;
};

bool CardId(const std::string& id);
struct Card {
  std::string id, name, description, persona, greeting, portrait, photo, voice_hash;
  std::vector<std::string> tags;
  std::string scenario;
  bool liked = false, favorite = false;
  int64_t likes = 0;
  std::string model_hash;
  double scale = .78, motion = 1, x = .93, y = .78;
  std::string catalogName{}, catalogGreeting{};
};

struct Role {
  std::string id;
  std::string name;
  std::string persona;
  std::string description, greeting, portrait, original, photo, voice_hash;
  std::vector<std::string> tags;
  bool voice = false;
  uint64_t revision = 0;
  std::string scenario, scenarioEdit;
  std::string catalogName{}, catalogGreeting{};
  // The editor stores the displayed value. An unchanged catalog prompt
  // must not override the raw card when Rust selects the persona.
  const std::string& EditorDefault() const { return original.empty() ? description : original; }
  std::string Prompt() const { return persona == EditorDefault() ? std::string() : persona; }
  std::string Description() const;
};

// Role profiles and device preferences only. Chat data belongs to the shared store.
class Guest {
 public:
  struct Model {
    std::string key;
    double scale = .78, motion = 1;
    bool live = true;
    std::vector<double> position;
  };
  struct Experience {
    std::string id, game, role, text;
    bool approved;
  };
  std::vector<Experience> experiences;
  void AddExperience(Experience item);
  std::vector<std::string> ApprovedMemories(const std::string& id) const;
  std::map<std::string,Model> models;
  // Role id -> (seat, opaque binding version). Not a game grant.
  struct AppRoles {
    std::map<std::string,std::pair<std::string,std::string>> seats;
    std::string companion = kBuiltin;
  };
  std::map<std::string,AppRoles> appRoles;
  AppRoles& RolesFor(const std::string& app) { return appRoles[app]; }
  const AppRoles& RolesFor(const std::string& app) const {
    static const AppRoles empty;
    auto it = appRoles.find(app);
    return it == appRoles.end() ? empty : it->second;
  }
  static bool ValidSeat(const std::string& seat) {
    return !seat.empty() && seat.size() <= 64 && seat.find_first_not_of(
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-.") == seat.npos;
  }
  std::map<std::string,std::string> voiceSamples, roleVoices;
  std::string Narration(const std::string& id) const;
  bool ValidNarration(const std::string& key) const;
  std::string engine = "local", cloudModel, localModel, systemVoice;
  // Only the display snapshot crosses processes, never a credential.
  std::string catalogDefault;
  int64_t catalogUpdated = 0;
  static Guest Read(const std::string& document);
  std::string Write() const;
  const std::vector<Role>& Roles() const { return roles_; }
  const Role& Get(const std::string& id) const;
  bool Retained(const std::string& id) const { return retained_.count(id) != 0; }
  void InstallCard(const Card& card);
  void Create(const std::string& id, const std::string& name, const std::string& persona, const std::string& greeting = std::string());
  void Edit(const std::string& id, uint64_t revision, const std::string& name,
            const std::string& persona, const std::string& greeting = std::string());
  void Remove(const std::string& id, uint64_t revision);
  void ArchiveRole(const std::string& id, uint64_t revision, bool reset = true);
  void SetScenario(const std::string& id, const std::string& value);
  void SetPhoto(const std::string& id, const std::string& photo);
  void SetVoice(const std::string& id, bool enabled);

 private:
  std::vector<Role> roles_;
  std::map<std::string, Card> retained_;
  void AppendMarketRow(const Card& card);
  Role& Find(const std::string& id);
  Role& Check(const std::string& id, uint64_t revision);
};
}  // namespace phub::local
