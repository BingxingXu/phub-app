#pragma once

#include "turn.h"
#include <cstdint>
#include <map>
#include <set>

namespace phub::local {
struct Failure { const char* code; };
inline constexpr char kBuiltin[] = "phub.builtin.xiaopi";
inline constexpr size_t kMaxCustomRoles = 32;

struct Lexicon {
  static constexpr size_t limit = 2 * 1024 * 1024;
  bool enabled = false;
  std::vector<uint8_t> csv;
  static Lexicon Read(const std::string& data);
  void Update(const std::string& action, bool next, const std::vector<uint8_t>& bytes);
  std::string Write() const;
};

struct Target {
  std::string role;
  std::string thread;  // Empty only when the caller omitted the field.
  bool operator==(const Target& other) const {
    return role == other.role && thread == other.thread;
  }
};

struct Transcript {
  std::vector<std::string> rows;
  int64_t updated_at = 0;
  uint64_t revision = 0;

  std::map<size_t, std::string> images{};
  std::vector<Message> Recent(size_t limit) const;
  const std::string& StoredMessage(const std::string& author, const std::string& text) const;
  const std::string& Replay(const std::string& text) const;
};

struct Preview {
  Target target;
  std::string text;
  int64_t updated_at;
};

struct Archive {
  Target target;
  std::string name;
  uint64_t revision;
  bool removed;
};

bool CardId(const std::string& id);
struct Card {
  std::string id, name, description, persona, greeting, portrait, photo, voice_hash;
  std::vector<std::string> tags;
  bool liked = false, favorite = false;
  int64_t likes = 0;
  std::string model_hash;
  double scale = .78, motion = 1, x = .93, y = .78;
};

struct Role {
  std::string id;
  std::string name;
  std::string persona;
  std::string description, greeting, portrait, original, photo, voice_hash;
  std::vector<std::string> tags;
  bool voice = false;
  uint64_t revision = 0;
  uint64_t profile_revision = 0;
  Transcript home;
  std::map<std::string, Transcript> threads;

  std::string Description() const;
};

class Guest;
// A draft belongs to this window. Drop it only after a durable first write
// or explicit deletion, never on a cancelled or failed turn.
class Drafts {
 public:
  std::string NewThread(const Guest& guest, const std::string& role, const std::string& candidate);
  bool Contains(const Target& target) const;
  void Forget(const Target& target);
  void Prune(const Guest& guest);

 private:
  std::map<std::string, std::string> handles_;
};

// Stored as one protected document so a role and its conversations cannot be
// partially deleted. Revisions invalidate outstanding work across windows.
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
  std::string ChatScene(const std::string& id, const std::string& scene) const;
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
  static Guest Read(const std::string& document, bool legacy_voice);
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
  std::vector<std::pair<Archive, Preview>> Archives() const;
  void ChangeArchive(const Archive& source, const Target& destination);
  void SetPhoto(const std::string& id, const std::string& photo);
  void SetVoice(const std::string& id, bool enabled);
  std::vector<Preview> Conversations() const;
  const Transcript& History(const Target& target, const Drafts& drafts) const;
  void Clear(const Target& target);
  std::set<std::string> Images() const;
  void Append(const Target& target, const Drafts& drafts, uint64_t revision,
              const std::string& prompt, const std::string& answer, int64_t now,
              const std::string& image = std::string());

 private:
  std::vector<Role> roles_;
  std::map<std::string, Card> retained_;
  struct Removed { Target target; std::string name; Transcript chat; };
  std::vector<Removed> removed_;
  Role& Find(const std::string& id);
  Role& Check(const std::string& id, uint64_t revision);
};
}  // namespace phub::local
