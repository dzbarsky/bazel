#!/usr/bin/env bash
# Train the JDK shipped in the release. Never use the runner's system Java.
set -euo pipefail

if [[ $# != 1 || ! -f "$1" || ! -x "$1" || -L "$1" ]]; then
  echo "Usage: $0 EXECUTABLE (a regular Linux x86-64 Bazel artifact)" >&2
  exit 1
fi
binary=$(realpath -- "$1")
# Stage beside the artifact so the verified executable can replace it atomically.
tmp=$(mktemp -d -- "${binary%/*}/.bazel-aot.XXXXXXXX")
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/workspace"
cd "$tmp/workspace"
cp "$binary" release.zip
# Bazel outputs can be read-only. Only the temporary copy needs to be writable.
chmod u+w release.zip

# Use the same profile layout for training and replay. Caller options follow
# this argument file so they can still override individual tuning defaults.
cat > bazel.jit <<'FLAGS'
-XX:ReservedCodeCacheSize=1g
-XX:SweeperThreshold=75
-XX:CompileThresholdScaling=0.8
-XX:-UseOnlyInlinedBimorphic
-XX:TypeProfileWidth=4
-XX:TypeProfileMajorReceiverPercent=70
FLAGS

# Exercise loading, Starlark evaluation, configuration and action creation
# without executing build actions or depending on a downstream workspace.
cat > MODULE.bazel <<'MODULE'
bazel_dep(name = "platforms", version = "1.0.0")
local_path_override(module_name = "platforms", path = "../platforms")
MODULE
cat > training.bzl <<'STARLARK'
def _impl(ctx):
    out = ctx.actions.declare_file(ctx.label.name + ".txt")
    ctx.actions.write(out, ctx.label.name)
    return [DefaultInfo(files = depset([out], transitive = [
        dep[DefaultInfo].files for dep in ctx.attr.deps
    ]))]

node = rule(implementation = _impl, attrs = {"deps": attr.label_list()})
STARLARK
cat > BUILD <<'STARLARK'
load(":training.bzl", "node")

[node(name = "leaf%d" % i) for i in range(1000)]
node(name = "root", deps = [":leaf%d" % i for i in range(1000)])
STARLARK

startup=(--batch --ignore_all_rc_files)
"$binary" "${startup[@]}" --output_user_root="$tmp/train" version
# Match the timestamp assigned in BlessFiles on every fresh extraction.
touch -d @4102444800 "$tmp"/train/install/*/A-server.jar
# Reuse the bundled platform definitions without downloading a repository.
cp -R "$tmp"/train/install/*/platforms "$tmp/platforms"
cat > "$tmp/platforms/MODULE.bazel" <<'MODULE'
module(name = "platforms")
host_platform = use_extension("//host:extension.bzl", "host_platform")
use_repo(host_platform, "host_platform")
MODULE

for alignment in 8 16; do
  flags=()
  if [[ $alignment == 16 ]]; then
    flags+=("--host_jvm_args=@$PWD/bazel.jit")
  fi
  "$binary" "${startup[@]}" --output_user_root="$tmp/train" \
    "${flags[@]}" \
    --host_jvm_args="-XX:ObjectAlignmentInBytes=$alignment" \
    --host_jvm_args="-XX:AOTCacheOutput=$PWD/bazel-$alignment.aot" \
    build --nobuild //:root
done

# Bazel stops extracting at install_base_key. Keep it last and distinguish
# the trained binary from the original and from other training runs.
cat release.zip bazel.jit bazel-*.aot | sha256sum | cut -c1-32 | tr -d '\n' > install_base_key
zip -qd release.zip install_base_key
zip -q release.zip bazel.jit bazel-*.aot install_base_key
staged="$tmp/bazel"
mv release.zip "$staged"
chmod --reference="$binary" "$staged"

# A successful command alone can hide a JVM fallback to ordinary startup.
for alignment in 8 16; do
  "$staged" "${startup[@]}" --output_user_root="$tmp/replay" \
    --host_jvm_args="-XX:ObjectAlignmentInBytes=$alignment" \
    --host_jvm_args=-XX:+PrintCommandLineFlags \
    --host_jvm_args="-Xlog:aot=info:file=$PWD/replay-$alignment.log" version > replay.flags
  if [[ $alignment == 16 ]]; then
    grep -q -- '-XX:TypeProfileWidth=4' replay.flags
  elif grep -q -- '-XX:TypeProfileWidth=4' replay.flags; then
    exit 1
  fi
  grep -F "bazel-$alignment.aot" "replay-$alignment.log"
  grep -F 'Using AOT-linked classes: true' "replay-$alignment.log"
done

# Users can disable both the archive and its compiler settings.
"$staged" "${startup[@]}" --output_user_root="$tmp/replay" \
  --host_jvm_args=-XX:ObjectAlignmentInBytes=16 --host_jvm_args=-XX:AOTMode=off \
  --host_jvm_args=-XX:+PrintCommandLineFlags version > disabled.log
if grep -E 'AOTCache=|TypeProfileWidth=4' disabled.log; then
  exit 1
fi

# Keep the original artifact intact if training or replay fails.
mv -fT -- "$staged" "$binary"
