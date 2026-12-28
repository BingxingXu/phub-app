#pragma once
#include <string>
#include <unordered_map>
#include <vector>
struct Context {
  std::unordered_map<size_t, std::string> lex;
  const std::string &sentence;
  Context(const std::string &);
  void apply(const std::string &, std::vector<std::string> &,
             std::vector<std::string> &, bool);
};
std::string predict(const std::string &);

void loadRules(const std::string &, const std::string &);
void change(std::string, std::string &, std::string &);
std::string body(std::string);
