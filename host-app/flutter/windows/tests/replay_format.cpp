#include "../helpers/business/public_replay.h"
#include <cassert>
#include <fstream>
#include <iostream>

int main(int argc,char** argv) {
  using phub::local::PublicReplay;
  assert(argc==2);
  std::ifstream input(argv[1]);
  const auto cases=nlohmann::json::parse(input);
  assert(!cases.empty());
  for (const auto& test:cases) {
    const auto& row=test.at("archive");
    const auto id=test.at("id").get<std::string>();
    std::vector<int> marks;
    int i=0;
    for (const auto& event:row.at("steps")) {
      assert(PublicReplay::Describe(id,row,i)==test.at("expected").at(i));
      if (PublicReplay::Highlight(id,event)) marks.push_back(i);
      ++i;
    }
    assert(test.at("marks")==marks);
    assert(PublicReplay::Describe(id,row,i)==test.at("expected").back());
  }
  std::cout<<"PASS Windows legacy replay from game events\n";
}
