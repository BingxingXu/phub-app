#pragma once
#include "roles.h"

namespace phub::video {
// Reinstalling a catalog card with no retained chats can reuse both the
// previous ID and profile revision. Bind consent to the actual prompt too.
struct WatchProfile {
  const std::string id,name,persona;
  const uint64_t revision;
  explicit WatchProfile(const local::Role& role)
      :id(role.id),name(role.name),persona(role.persona),revision(role.profile_revision) {}
  bool Matches(const local::Role& role) const {
    return id==role.id && revision==role.profile_revision && name==role.name && persona==role.persona;
  }
};
}  // namespace phub::video
