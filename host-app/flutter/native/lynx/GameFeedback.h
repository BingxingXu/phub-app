#pragma once
#include <algorithm>
#include <deque>
#include <string>
#include <vector>

namespace phub {
// Match only the public headline supplied by the game.
class GameFeedback {
  using Lines = std::vector<std::string>;
  std::deque<std::string> recent_;

  static Lines Split(const std::string& text, char delimiter) {
    Lines out;
    for (size_t pos = 0;;) {
      const auto end = text.find(delimiter,pos);
      if (end > pos) out.push_back(text.substr(pos,end-pos));
      if (end == std::string::npos) return out;
      pos = end+1;
    }
  }
  static std::string Trim(const std::string& value) {
    const auto start = value.find_first_not_of(" \t\r");
    return start == std::string::npos ? "" :
        value.substr(start,value.find_last_not_of(" \t\r")-start+1);
  }
  // This is an already validated host import. Support both CSV layouts,
  // doubled quotes and TSV without interpreting keys as expressions.
  static Lines Fields(const std::string& line) {
    const char delimiter = line.find('\t') == std::string::npos ? ',' : '\t';
    Lines fields;
    std::string field;
    bool quoted = false;
    for (size_t i=0;i<line.size();++i) {
      if (line[i] == '"') {
        if (quoted && i+1 < line.size() && line[i+1] == '"') { field.push_back('"'); ++i; }
        else quoted = !quoted;
      } else if (!quoted && line[i] == delimiter) {
        fields.push_back(Trim(field));
        field.clear();
      } else field.push_back(line[i]);
    }
    if (quoted || fields.empty() || fields.size()>2) return {};
    fields.push_back(Trim(field));
    return fields;
  }
  std::string Pick(const Lines& lines) const {
    for (const auto& line : lines)
      if (std::find(recent_.begin(),recent_.end(),line)==recent_.end()) return line;
    for (const auto& prev : recent_)
      if (std::find(lines.begin(),lines.end(),prev)!=lines.end()) return prev;
    return {};
  }
 public:
  void Reset() { recent_.clear(); }
  void Remember(const std::string& line) {
    recent_.push_back(line);
    if (recent_.size()>30) recent_.pop_front();
  }
  std::string Reply(const std::string& event,const std::string& csv,const std::string& builtIn) const {
    if (event.empty()) return {};
    Lines matches;
    size_t longest = 0;
    if (csv.size() <= 2*1024*1024) {
      size_t start = csv.compare(0,3,"\xef\xbb\xbf") == 0 ? 3 : 0;
      while (start < csv.size()) {
        const auto end = csv.find_first_of("\r\n",start);
        auto fields = Fields(csv.substr(start,end-start));
        start = end == std::string::npos ? csv.size() : end+1;
        if (fields.empty() || fields[1].empty() || fields[1].size()>320 ||
            fields[1].find_first_of("<>[]{}") != std::string::npos) continue;
        auto keys = fields.size()==2 ? fields[0] : fields[2];
        for (const auto* sep : {"、","　"}) {
          size_t pos = 0;
          while ((pos = keys.find(sep,pos)) != std::string::npos) keys.replace(pos,3," ");
        }
        std::replace(keys.begin(),keys.end(),'|',' ');
        for (const auto& key : Split(keys,' ')) {
          if (key.size()<longest || event.find(key)==std::string::npos) continue;
          if (key.size()>longest) { longest=key.size(); matches.clear(); }
          matches.push_back(fields[1]);
        }
      }
    }
    if (!matches.empty()) return Pick(matches);
    for (const auto& row : Split(builtIn,'\n')) {
      const auto fields = Split(row,'|');
      if (fields.size()!=4) continue;
      const auto keys = Split(fields[1],' ');
      if (std::find(keys.begin(),keys.end(),event)==keys.end()) continue;
      for (const auto& line : Split(fields[2],' '))
        matches.push_back(line + "。");
      return Pick(matches);
    }
    return {};
  }
};
}  // namespace phub
