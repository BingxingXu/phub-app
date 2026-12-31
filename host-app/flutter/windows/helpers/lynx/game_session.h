#pragma once
#include "../business/game_archive.h"
#include <climits>
#include "pilot_decision.h"
#include <chrono>
#include <set>

namespace phub::lynx_host {
// Only called on the helper's window thread. Uncommitted choices are kept
// in DPAPI storage and never returned in progress or sent to another seat.
class GameSession {
 public:
  struct Host {
    std::function<bool(const std::wstring&)> approve;
    std::function<std::string(const nlohmann::json&)> choose;
    std::function<bool()> modelPresent;
    std::function<void(const nlohmann::json&)> progress;
  };
 private:
  using J = nlohmann::json;
  std::string app_, release_, previous_;
  std::string owner_, selection_, version_, handle_, paused_, finished_, actor_;
  J state_, turn_, options_;
  unsigned epoch_ = 0;
  static int64_t Now() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(
      std::chrono::system_clock::now().time_since_epoch()).count();
  }
  static void Check(bool ok, const char* code = "invalid_value") {
    if (!ok) throw local::Failure{code};
  }
  static bool Text(const J& v) {
    return v.is_string() && PilotDecision::Text(v.get<std::string>(), 256);
  }
  struct Table {
    std::string human;
    std::set<std::string> agents;
  };
  static Table ValidateSpec(const J& spec) {
    Table table;
    const auto& seats = spec.at("seats");
    const auto& budget = spec.at("budget");
    const auto& expressions = spec.at("expressions");
    Check(spec.size() == 6 && spec.at("protocolVersion") == 1 && Text(spec.at("rulesVersion")) &&
      spec.at("seed").is_number_integer() && seats.is_array() && seats.size() <= 5 &&
      budget.is_object() && budget.size() == 2 &&
      budget.at("ttlMs").is_number_integer() && budget.at("ttlMs") > 0 && budget.at("ttlMs") <= 1800000 &&
      budget.at("maxRequests").is_number_integer() && budget.at("maxRequests") > 0 && budget.at("maxRequests") <= 128 &&
      expressions.is_array() && !expressions.empty() && expressions.size() <= 2);
    std::set<std::string> modes;
    for (const auto& mode : expressions) {
      Check(mode == "lines" || mode == "action", "unavailable");
      Check(modes.insert(mode.get<std::string>()).second);
    }
    for (const auto& seat : seats) {
      Check(seat.size() == 2 && Text(seat.at("seatId")));
      const auto id = seat.at("seatId").get<std::string>();
      Check(id.size() <= 64 && id.find_first_not_of(
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-.") == id.npos);
      if (seat.at("controller") == "human") {
        Check(table.human.empty());
        table.human = id;
      } else Check(seat.at("controller") == "agent" && table.agents.insert(id).second);
    }
    Check(!table.agents.empty() && table.agents.size() <= 4 && !table.agents.count(table.human));
    return table;
  }
  static J View(const J& s) {
    const auto& records = s.at("records");
    J v{{"spec",s.at("spec")},{"handle",s.at("handle")},{"revision",records.size()},{"records",records}};
    if (s.contains("pending")) {
      const auto& p = s.at("pending");
      const auto& actors = p.at("turn").at("actors");
      const auto& choices = p.at("choices");
      v["pending"] = {{"total",actors.size()},{"received",choices.size()}};
      const auto human = ValidateSpec(s.at("spec")).human;
      if (!human.empty() && actors == J::array({human}) && choices.contains(human))
        v["sealedHumanChoice"] = choices.at(human);
    }
    return {{"ok",true},{"session",v}};
  }
  static J Receipt(size_t revision, const J& events) {
    return {{"ok",true},{"receipt",{{"revision",revision},{"publicEvents",events}}}};
  }
  // The version changes at every checkpoint. Old windows cannot overwrite
  // a resumed game, including after a long-running model call or dialog.
  void Save(J next, bool create = false) {
    const auto version = local::Scope();
    if (!next.is_null()) {
      next["version"] = version;
      next["time"] = Now();
      next.erase("hidden");
      Check(next.dump().size() <= 1024 * 1024, "storage_error");
    }
    local::GameArchive(owner_,app_, [&](std::string& raw) {
      auto rows = raw.empty() ? J::array() : J::parse(raw);
      Check(rows.is_array(), "storage_error");
      if (!create) {
        auto it = std::find_if(rows.begin(), rows.end(), [&](const J& row){ return row.at("version") == version_; });
        Check(it != rows.end(), "stale_turn");
        if (next.contains("release") && it->at("release") != next.at("release")) {
          Check(!previous_.empty() && it->at("release")==previous_ &&
                next.at("release")==release_,"version_mismatch");
          local::BackupGameSave(owner_,app_,version_,it->dump());
        }
        rows.erase(it);
      }
      if (!next.is_null()) rows.insert(rows.begin(), next);
      raw = rows.dump();
      return true;
    });
    state_ = std::move(next);
    version_ = version;
  }
  void Confirm(const Host& host, const std::wstring& message) {
    const auto epoch = epoch_;
    const bool approved = host.approve(message);
    Check(epoch == epoch_, "closed");
    Check(approved, "cancelled");
  }
  J Open(const Host& host, bool create, const J& input) {
    J s;
    if (create) {
      Check(handle_.empty(), "busy");
      ValidateSpec(input);
      s = {{"release",release_},{"spec",input},{"records",J::array()},
           {"limit",input.at("budget").at("maxRequests")},{"used",0},{"until",0}};
    } else {
      Check(input.size() == 1);
      const auto desired = selection_.empty() ? version_ : selection_;
      local::GameArchive(owner_,app_, [&](std::string& raw) {
        Check(!raw.empty(), "closed");
        for (const auto& row : J::parse(raw)) {
          if (!row.contains("records")) continue;
          if (!desired.empty() && row.at("version") != desired) continue;
          if (desired.empty() && row.at("release") != release_ &&
              (previous_.empty() || row.at("release") != previous_)) {
            if (s.is_null()) s = row;  // Preserve version_mismatch if none match.
            continue;
          }
          s = row;
          break;
        }
        return false;
      });
      Check(!s.is_null(), "closed");
      if (s.at("release") != release_) {
        // The reviewed successor explicitly accepts the old ledger format.
        // Never carry its authorization window across a release boundary.
        Check(!previous_.empty() && s.at("release") == previous_,"version_mismatch");
        s["release"] = release_;
        s["until"] = 0;

      }
    }
    const auto table = ValidateSpec(s.at("spec"));
    const auto ttl = s.at("spec").at("budget").at("ttlMs").get<int>();
    const auto cast = local::GameCast(owner_,app_);
    std::wstring names;
    if (!s.contains("bindings")) s["bindings"] = J::object();
    Check(s["bindings"].is_object(),"storage_error");
    if (create) {
      for (const auto& [seat,role] : cast)
        if (table.agents.count(seat)) s["bindings"][seat] = role.version;
    }
    for (const auto& [seat,version] : s["bindings"].items()) {
      Check(table.agents.count(seat) && cast.count(seat) && cast.at(seat).version == version,"version_mismatch");
      names += L"\n" + std::wstring(seat.begin(),seat.end()) + L" 席使用角色设定：" + cast.at(seat).name;
    }
    const int used = s.at("used").get<int>(), limit = s.at("limit").get<int>();
    Check(limit > 0 && used >= 0 && used <= limit && limit <= INT_MAX - 2, "budget_exhausted");
    const int extra = used == limit ? 2 : 0;
    const bool renew = s.at("until") <= Now();
    const auto duration = ttl % 60000 == 0 ? std::to_wstring(ttl / 60000) + L" 分钟" :
      ttl % 1000 == 0 ? std::to_wstring(ttl / 1000) + L" 秒" : std::to_wstring(ttl) + L" 毫秒";
    Confirm(host, std::wstring(create ? L"开新局" : L"恢复对局") +
      (table.human.empty() ? L"（旁观，" : L"（你扮演 " + std::wstring(table.human.begin(),table.human.end()) + L"，") +
      std::to_wstring(table.agents.size()) + L" 个模型席位）" +
      L"？各席仅使用本机模型。已用 " + std::to_wstring(used) + L"/" + std::to_wstring(limit) +
      L" 次。" + (extra ? L"追加 2 次请求。" : L"") + (renew ? L"授权 " + duration + L"。" : L"沿用剩余授权时间。") + names);
    if (renew) s["until"] = Now() + ttl;
    Check(s.at("until") > Now(), "session_expired");
    s["limit"] = limit + extra;
    s["handle"] = local::Scope();
    const auto old = version_;
    if (!create) version_ = s.at("version").get<std::string>();
    try { Save(s, create); } catch (...) { version_ = old; throw; }
    handle_ = s.at("handle").get<std::string>();
    selection_.clear();
    paused_.clear();
    finished_.clear();
    return View(state_);
  }
  static J Options(const J& input, const J& spec) {
    const auto& actions = input.at("actions");
    const auto mode = input.value("expression",std::string("action"));
    const auto& modes = spec.at("expressions");
    const bool simple = mode == "action";
    Check(input.is_object() && input.size() == 2 + input.count("expression") && input.contains("observation") &&
      std::find(modes.begin(),modes.end(),mode) != modes.end() && actions.is_array() &&
      !actions.empty() && actions.size() <= 12 && input.dump().size() <= 16384);
    J out = J::array();
    std::set<std::string> ids;
    for (const auto& a : actions) {
      Check(a.size() == (simple ? 2u : 3u) && Text(a.at("label")) && Text(a.at("id")) &&
        ids.insert(a.at("id").get<std::string>()).second);
      J choice{{"actionId",a.at("id")}};
      if (simple) out.push_back(choice);
      else {
        const auto& lines = a.at("lineIds");
        Check(lines.is_array() && !lines.empty());
        std::set<std::string> seen;
        for (const auto& line : lines) {
          Check(Text(line) && seen.insert(line.get<std::string>()).second);
          choice["lineId"] = line;
          out.push_back(choice);
        }
      }
    }
    Check(out.size() <= 12);
    return out;
  }
  void Collect(J turn) {
    turn.erase("protocolVersion");
    turn.erase("handle");
    const size_t n = state_.at("records").size();
    Check(turn.at("expectedRevision").is_number_integer() && turn.at("expectedRevision") == n &&
          Text(turn.at("turnId")), "stale_turn");
    const auto& actors = turn.at("actors");
    const auto& spec = state_.at("spec");
    const auto table = ValidateSpec(spec);
    Check(actors.is_array() && !actors.empty() && actors.size() <= spec.at("seats").size() &&
      turn.at("inputs").is_object() && turn.at("inputs").size() == actors.size());
    const bool singleHuman = !table.human.empty() && actors == J::array({table.human});
    Check(turn.size() == (singleHuman ? 5u : 4u) && singleHuman == turn.contains("humanChoice"));
    J p{{"turn",turn},{"choices",J::object()},{"corrected",J::object()}};
    std::set<std::string> seen;
    for (const auto& actor : actors) {
      Check(Text(actor));
      const auto seat = actor.get<std::string>();
      Check((table.agents.count(seat) || seat == table.human) && seen.insert(seat).second &&
        turn.at("inputs").contains(seat));
      const auto& input = turn.at("inputs").at(seat);
      const auto options = Options(input,spec);
      if (singleHuman) {
        const auto& c = turn.at("humanChoice");
        Check(std::find(options.begin(),options.end(),c) != options.end(), "invalid_action");
        p["choices"][seat] = c;
        p["proposalId"] = local::Scope();
      } else if (seat == table.human) Check(!options.front().contains("lineId"),"unavailable");
    }
    if (state_.contains("pending")) {
      Check(state_.at("pending").at("turn") == turn, "stale_turn");
    } else {
      Check(state_.at("until") > Now(), "session_expired");
      auto next = state_;
      next["pending"] = p;
      Save(next);
    }
    turn_ = std::move(turn);
  }

  void Seal(const Host& host, const J& choice) {
    Check(state_.at("until") > Now(), "session_expired");
    auto next = state_;
    auto& p = next["pending"];
    p["choices"][actor_] = choice;
    if (p.at("choices").size() == turn_.at("actors").size()) p["proposalId"] = local::Scope();
    Save(next);
    host.progress({{"handle",handle_},{"turnId",turn_.at("turnId")},
      {"received",state_.at("pending").at("choices").size()},{"total",turn_.at("actors").size()}});
  }
  J Next(const Host& host, PilotDecision& job) {
    const auto& actors = turn_.at("actors");
    const auto& p = state_.at("pending");
    const auto& choices = p.at("choices");
    if (p.contains("proposalId"))
      return {{"ok",true},{"proposal",{{"proposalId",p.at("proposalId")},{"choices",choices}}}};
    Check(state_.at("until") > Now(), "session_expired");
    const auto human = ValidateSpec(state_.at("spec")).human;
    if (!human.empty() && turn_.at("inputs").contains(human) && !choices.contains(human)) {
      actor_ = human;
      const auto actions = turn_.at("inputs").at(human).at("actions");
      const auto epoch = epoch_;
      const auto choice = host.choose(actions);
      Check(epoch == epoch_, "closed");
      Check(!choice.empty(), "cancelled");
      Check(std::any_of(actions.begin(), actions.end(), [&](const J& a) { return a.at("id") == choice; }),
            "invalid_action");
      Seal(host,{{"actionId",choice}});
      return Next(host,job);
    }
    for (const auto& seat : actors) {
      actor_ = seat.get<std::string>();
      if (choices.contains(actor_)) continue;
      Check(state_.at("used") < state_.at("limit"), "budget_exhausted");
      Check(host.modelPresent(), "model_missing");
      const auto& input = turn_.at("inputs").at(actor_);
      options_ = Options(input,state_.at("spec"));
      Check(options_.size() <= 12);
      job.context["seatId"] = actor_;
      const auto& observation = input.at("observation");
      job.prompt = observation.is_string() ? observation.get<std::string>() : observation.dump();
      for (const auto& choice : options_) {
        const auto id = std::to_string(job.actions.size());
        for (const auto& action : input.at("actions")) {
          if (action.at("id") != choice.at("actionId")) continue;
          job.actions.push_back({{"id",id},{"label",action.at("label")}});
          // Public ballot numbers start at one. Keep the private zero-based
          // mapping exclusively in the accepted choice returned by Rig.
          if (choice.contains("lineId"))
            job.context["lineIds"][std::to_string(job.actions.size())] = choice.at("lineId");
        }
      }
      if (state_.at("bindings").contains(actor_)) {
        auto cast = local::GameCast(owner_,app_);
        Check(cast.count(actor_) && cast.at(actor_).version == state_.at("bindings").at(actor_),"version_mismatch");
        job.seatRole = cast.at(actor_).role;
        job.seatVersion = cast.at(actor_).version;
      }
      Check(job.prompt.size() <= 16384);
      auto next = state_;
      next["used"] = state_.at("used").get<int>() + 1;
      Save(next);
      return nullptr;
    }
    throw local::Failure{"stale_turn"};
  }
  static void CheckPublicText(const J& object, const char* key, size_t limit) {
    if (!object.contains(key)) return;
    const auto& text = object.at(key);
    Check(text.is_string() && text.get_ref<const std::string&>().size() <= limit &&
          PilotDecision::Text(text.get_ref<const std::string&>(),limit));
  }
  J Commit(const J& in) {
    const auto& events = in.at("publicEvents");
    const auto& id = in.at("proposalId");
    const auto n = in.at("expectedRevision").get<size_t>();
    Check(in.size() == 5 && Text(id) && in.at("expectedRevision").is_number_integer() && in.at("expectedRevision") == n &&
          events.is_array() && events.size() == 1 && events.dump().size() <= 65536 && events.front().at("revision") == n + 1);
    const auto& event = events.front();
    CheckPublicText(event,"summary",8192);
    CheckPublicText(event,"line",2048);
    Check(!event.contains("highlight") || event.at("highlight").is_boolean());
    if (event.contains("result")) {
      CheckPublicText(event.at("result"),"label",512);
      CheckPublicText(event.at("result"),"summary",8192);
    }
    const auto& records = state_.at("records");
    if (n < records.size()) {
      Check(records.at(n).at("proposalId") == id && records.at(n).at("publicEvents") == events, "stale_turn");
    } else {
      Check(n == records.size() && state_.contains("pending"), "stale_turn");
      const auto& p = state_.at("pending");
      Check(p.contains("proposalId") && p.at("proposalId") == id, "stale_turn");
      auto next = state_;
      next["records"].push_back({{"turnId",p.at("turn").at("turnId")},{"proposalId",id},
        {"revision",n+1},{"publicEvents",events},{"choices",p.at("choices")}});
      next.erase("pending");
      Save(next);
    }
    return Receipt(n+1,events);
  }

 public:
  void Init(std::string owner, std::string selection,std::string app,std::string release,std::string previous) {
    app_ = std::move(app);
    release_ = std::move(release);
    previous_ = std::move(previous);
    owner_ = std::move(owner);
    selection_ = std::move(selection);
  }
  void ValidateLive(const std::string& handle, const J* revision = nullptr) const {
    Check(!handle.empty() && handle == handle_ && state_.at("until") > Now(), "closed");
    if (revision) Check(revision->is_number_integer() && *revision == state_.at("records").size(), "stale_turn");
    local::GameArchive(owner_,app_, [&](std::string& data) {
      for (const auto& row : J::parse(data)) if (row.at("version") == version_) return false;
      throw local::Failure{"closed"};
    });
  }
  void Revoke() {
    ++epoch_;
    if (!handle_.empty()) paused_ = handle_;
    handle_.clear();
    finished_.clear();
    turn_ = options_ = nullptr;
  }
  bool Cancels(const std::string& op, const std::string& raw) const {
    if (op != "pause" && op != "abort") return false;
    const auto j = J::parse(raw,nullptr,false);
    return !handle_.empty() && j.is_object() && j.size() == 2 && j.contains("handle") &&
      j.at("handle") == handle_ && j.contains("protocolVersion") && j.at("protocolVersion") == 1;
  }
  J Complete(const Host& host, const std::string& result, PilotDecision& job) {
    Check(!handle_.empty(), "closed");
    for (size_t i=0;i<options_.size();++i) {
      if (result != std::to_string(i)) continue;
      Seal(host,options_.at(i));
      return Next(host,job);
    }
    auto next = state_;
    Check(!next.at("pending").at("corrected").contains(actor_), "invalid_action");
    next["pending"]["corrected"][actor_] = true;
    Save(next);
    return Next(host,job);
  }
  J Invoke(const Host& host, const std::string& op, const std::string& raw, PilotDecision& job) {
    const auto in = J::parse(raw);
    Check(in.is_object() && in.at("protocolVersion") == 1,"version_mismatch");
    if (op == "support" && in.size() == 1) return {{"ok",true},{"protocolVersion",1}};
    if (op == "createSession" || op == "resumeSession") return Open(host,op=="createSession",in);
    if (op == "prepareLiveCoach" || op == "act") throw local::Failure{"unavailable"};
    const auto h = in.at("handle").get<std::string>();
    Check(!h.empty(),"closed");
    if (op == "pause" && in.size() == 2 && (h == handle_ || (handle_.empty() && h == paused_))) {
      Revoke();
      return {{"ok",true}};
    }
    if (op == "finish" && h == finished_ && in.size() == 3 && state_.at("result") == in.at("result"))
      return Receipt(state_.at("steps").size(),J::array());
    Check(h == handle_,"closed");
    if (op != "abort") Check(state_.at("until") > Now(),"session_expired");
    local::GameArchive(owner_,app_, [&](std::string& data) {
      for (const auto& row : J::parse(data)) if (row.at("version") == version_) return false;
      throw local::Failure{"closed"};
    });
    if (op == "collect") { Collect(in); return Next(host,job); }
    if (op == "commit") return Commit(in);
    if (op == "abort" && in.size() == 2) {
      Confirm(host,L"放弃本局并删除未完成的记录？");
      Save(nullptr);
      Revoke();
      version_.clear();
      return {{"ok",true}};
    }
    if (op == "finish" && in.size() == 3) {
      const auto& records = state_.at("records");
      Check(!records.empty() && !state_.contains("pending"),"stale_turn");
      J steps = J::array();
      for (const auto& r : records) steps.push_back(r.at("publicEvents").front());
      Check(steps.back().contains("result") && steps.back().at("result") == in.at("result"),"stale_turn");
      Save({{"bindings",state_.at("bindings")},{"steps",steps},{"result",in.at("result")},{"watch",ValidateSpec(state_.at("spec")).human.empty()}});
      finished_ = handle_;
      handle_.clear();
      turn_ = options_ = nullptr;
      return Receipt(state_.at("steps").size(),J::array());
    }
    throw local::Failure{"unavailable"};
  }
};
}  // namespace phub::lynx_host
