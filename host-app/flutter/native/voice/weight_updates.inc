namespace {
Weights ParseCompanions(const std::string& text) {
  return BuildWeights(phub::catalog::Companions(text));
}

void CheckKnown(const Weights& known, const Weights& next) {
  for (const auto& old : known) {
    if (old->id.compare(0,6,"phub-v") || old->id=="phub-v2") continue;
    auto found = std::find_if(next.begin(),next.end(),[&](const auto& item) { return item->id == old->id; });
    Require(found != next.end() && (*found)->url == old->url && (*found)->digest == old->digest &&
            (*found)->pack.total == old->pack.total);
  }
}
} // namespace

int phub_weight_catalog(const char* root, const char* rows) {
  try {
    if (!root || !*root) return 0;
    const auto dir = fs::u8path(root);
    auto cache = dir / "companion-v1";
    if (!rows && !fs::exists(cache)) return 1;
    fs::create_directories(dir);
    Require(fs::is_directory(fs::symlink_status(dir)));
    PackLock lock(dir / "companion.lock");
    Weights disk;
    if (fs::exists(fs::symlink_status(cache))) {
      Require(Regular(cache) && fs::file_size(cache) <= 32768);
      std::ifstream input(cache,std::ios::binary);
      std::string data(static_cast<size_t>(fs::file_size(cache)), '\0');
      Require(static_cast<bool>(input.read(data.data(),static_cast<std::streamsize>(data.size()))));
      try { disk = ParseCompanions(data); }
      catch (...) { if (!rows) throw; }
    }
    auto next = rows ? ParseCompanions(rows) : std::move(disk);
    std::lock_guard<std::mutex> guard(weightLock);
    CheckKnown(weights,next);
    if (rows) {
      CheckKnown(disk,next);
      auto partial = dir / "companion-v1.partial";
      Require(!fs::exists(fs::symlink_status(partial)) || Regular(partial));
      std::ofstream output(partial,std::ios::binary | std::ios::trunc);
      output << rows;
      output.close();
      Require(output.good());
      fs::rename(partial,cache);
    }
    for (auto& item : next) {
      if (std::none_of(weights.begin(),weights.end(),[&](const auto& old){return old->id==item->id;}))
        weights.emplace_back(std::move(item));
    }
    return 1;
  } catch (...) { return 0; }
}
