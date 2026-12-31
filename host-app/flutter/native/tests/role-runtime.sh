# Sourced by portable tests of the production role store.
role_runtime=$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../native/rig-runtime" && pwd)
role_archive=${PHUB_RIG_LIB:-${PHUB_TEST_RIG_LIB:-}}
if [[ -z $role_archive ]]; then
  cargo build --locked --manifest-path "$role_runtime/Cargo.toml" --target-dir "$role_runtime/target"
  role_archive="$role_runtime/target/debug/libphub_rig_runtime.a"
fi
role_libs=("$role_archive")
if [[ $(uname -s) == Darwin ]]; then
  role_libs+=(-framework CoreFoundation -framework Security -Wl,-dead_strip)
else
  role_libs+=(-ldl -lpthread -lm)
fi
