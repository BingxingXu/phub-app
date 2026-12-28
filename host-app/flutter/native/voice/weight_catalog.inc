// Entries never move or disappear. Installers can hold a Pack while a new
// version is appended, and saved selections use stable IDs, not indices.
struct Weight {
  const std::string id, file, title, digest, url;
  const int projector;
  Pack pack;
  Pack* followUp = nullptr; // protected by weightLock
  Weight(const std::string& key, const std::string& name, const std::string& label,
         int vision, int64_t bytes, const std::string& hash, const std::string& address)
    : id(key), file(name+".gguf"), title(label), digest(hash), url(address), projector(vision),
      pack(name, {{file.c_str(),bytes,digest.c_str(),url.c_str()}}) {}
};
using Weights = std::vector<std::unique_ptr<Weight>>;
std::mutex weightLock;
Weights BuildWeights(const phub::catalog::Pins& pins) {
  Weights result;
  for (const auto& pin : pins)
    result.emplace_back(std::make_unique<Weight>(pin.id,pin.name,pin.title,pin.projector,pin.bytes,pin.digest,pin.url));
  return result;
}
Weights weights = BuildWeights(phub::catalog::Builtin());
Weight* WeightAt(int index) {
  return index >= 0 && static_cast<size_t>(index) < weights.size() ? weights[index].get() : nullptr;
}
