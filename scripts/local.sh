# Where this machine's build state lives, kept out of the published tree:
# the signing key, the engine library, the FHS sandbox link and the APK output.
# Nothing here is needed to read or modify the port; point MONOMOON_LOCAL
# somewhere else if you would rather keep it under your home directory.
ROOT="${ROOT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
LOCAL="${MONOMOON_LOCAL:-$(cd "$ROOT/.." && pwd)/monomoon-build}"
mkdir -p "$LOCAL/build"
export ROOT LOCAL
