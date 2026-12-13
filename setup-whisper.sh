#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
WHISPER_DIR="$ROOT/tools/whisper"
SOURCE_DIR="$WHISPER_DIR/whisper.cpp"
MODEL_DIR="$WHISPER_DIR/models"
MODEL="$MODEL_DIR/ggml-base-q5_1.bin"
MODEL_URL="https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin"

if [[ "$(uname -s)" != "Linux" ]]; then
  echo "This setup script builds the Linux whisper.cpp binary. On Windows, build whisper.cpp with CMake and place whisper-cli.exe under tools/whisper/." >&2
  exit 1
fi

for tool in git cmake curl; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "Missing required tool: $tool. Install git, CMake, and curl, then retry." >&2
    exit 1
  fi
done

if ! command -v c++ >/dev/null 2>&1 && ! command -v g++ >/dev/null 2>&1; then
  echo "Missing a C++ compiler. Install build-essential (or an equivalent C++ toolchain), then retry." >&2
  exit 1
fi

mkdir -p "$WHISPER_DIR" "$MODEL_DIR"

if [[ ! -d "$SOURCE_DIR/.git" ]]; then
  git clone --depth 1 https://github.com/ggml-org/whisper.cpp.git "$SOURCE_DIR"
fi

cmake -S "$SOURCE_DIR" -B "$SOURCE_DIR/build" \
  -DCMAKE_BUILD_TYPE=Release \
  -DWHISPER_BUILD_TESTS=OFF \
  -DWHISPER_BUILD_EXAMPLES=ON \
  -DWHISPER_BUILD_SERVER=OFF
cmake --build "$SOURCE_DIR/build" --target whisper-cli --parallel "${ECHO_BUILD_JOBS:-2}"

BUILT_BINARY="$SOURCE_DIR/build/bin/whisper-cli"
if [[ ! -x "$BUILT_BINARY" ]]; then
  echo "CMake completed but whisper-cli was not found at $BUILT_BINARY" >&2
  exit 1
fi
install -m 755 "$BUILT_BINARY" "$WHISPER_DIR/whisper-cli"

if [[ ! -s "$MODEL" ]] || [[ "$(wc -c < "$MODEL")" -lt 10000000 ]]; then
  TEMP_MODEL="$MODEL.tmp.$$"
  trap 'rm -f "$TEMP_MODEL"' EXIT
  curl --fail --location --retry 3 "$MODEL_URL" --output "$TEMP_MODEL"
  if [[ "$(wc -c < "$TEMP_MODEL")" -lt 10000000 ]]; then
    echo "Downloaded model file is unexpectedly small; refusing to install it." >&2
    exit 1
  fi
  mv "$TEMP_MODEL" "$MODEL"
  trap - EXIT
fi

echo "whisper.cpp is ready."
echo "  Binary: $WHISPER_DIR/whisper-cli"
echo "  Model:  $MODEL"
