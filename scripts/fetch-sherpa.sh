#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p app/libs
src=app/libs/sherpa-onnx.aar.download
trap 'rm -f "$src"' EXIT
curl --fail --location --retry 2 --proto '=https' -o "$src" 'https://huggingface.co/csukuangfj/sherpa-onnx-libs/resolve/8d4c5a32ac023c588e1a6532f187e0d17e46765e/android/aar/1.12.20/sherpa-onnx-static-link-onnxruntime-1.12.20.aar'
echo "f12576580e15149fb8727b7027f424c20392ef50edf4cbcb02bdf2985d9ea2ea  $src" | sha256sum -c -
# Keep the ABI selected by the application; avoid duplicate C++ runtimes from an imported AAR.
python3 - "$src" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z, zipfile.ZipFile('app/libs/sherpa-onnx.aar','w',zipfile.ZIP_DEFLATED) as out:
    names=z.namelist()
    assert 'classes.jar' in names and 'jni/arm64-v8a/libsherpa-onnx-jni.so' in names
    for name in names:
        if name.startswith('jni/') and not name.startswith('jni/arm64-v8a/'): continue
        out.writestr(name,z.read(name))
PY
