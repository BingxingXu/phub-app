#!/usr/bin/env bash
set -euo pipefail
# Prefer the MSVC linker over /usr/bin/link.
export PATH="$(cygpath -u "$VCToolsInstallDir")/bin/Hostx64/x64:$PATH"
bash prepare.sh windows "$(cygpath -u "$PHUB_SDK")"
