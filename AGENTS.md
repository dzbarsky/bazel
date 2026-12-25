# hermeticbuild/bazel: master and rolling releases

`master` in `hermeticbuild/bazel` is the maintained fork: all custom Bazel patches
must be present on top of a recent `bazelbuild/bazel:master`. Keep new fixes
on the fork's `master`, then cut each release branch from that commit.
The local remote names used here are `origin` for `bazelbuild/bazel` and
`fork` for `hermeticbuild/bazel`; check `git remote -v` before pushing.

## Updating master and keeping the patches

1. Fetch `origin/master`, `fork/master`, and
   `fork/codex/bazel-9.4-jvm-buildbuddy-release`. Work in a clean worktree
   branched from `fork/master`. Never reset, stash, or switch a dirty user
   checkout just to update the fork's remote `master`.
2. Record `git merge-base origin/master fork/master`, the old `fork/master`
   SHA, and the old upstream base. Rebase the complete fork commit series onto
   the fetched `origin/master`. Inspect `git range-diff` between the old and
   new series; account for every omitted or changed commit. Only omit a patch
   if upstream provides the same behavior or the relevant upstream code was
   removed. Resolve BUILD dependencies against the current upstream targets.
3. Inspect new commits on the 9.4 fork release branch. Cherry-pick any
   functional fix that is missing from both upstream and the fork's rebased
   `master`. Prefer the upstream original when the 9.4 commit is a backport.
   Do not import 9.4 version stamps or changes that only repair a 9.4 BUILD
   label. Verify omitted fixes using ancestor checks, stable patch IDs, or the
   actual code and tests when APIs differ.
4. The last 9.4 commit accounted for on 2026-11-22 is
   `ac2f7c134d55e8bb30ccfaf3e45c2b6e8a8b733a`. Since the previous audit at
   `c58684a6114`, upstream supplied the JAVA_HOME fix (`535d6331d6f`) and
   the rolling JDK update (`30789d19b83`). Fork master already uses macos-26
   for the ARM64 prebuilt. The remaining commit stamped the 9.4 release.
   Update this baseline after checking subsequent 9.4 commits.
   Preserve #31767 (`a2cbc1f4b4`, shared discovered inputs) on fork master.
   Upstream reverted it in `bcb0ceca09`; the earlier upstream landing by
   itself is not evidence the feature remains upstream.
5. Commit the rebase adaptations and any new patches on master. Test the
   changed behavior and the release scripts. Push the staging commit to
   `fork/master`. Use a normal push when it fast-forwards; when rebasing
   existing fork commits requires a rewrite, use
   `--force-with-lease=refs/heads/master:<recorded-old-fork-master-SHA>`.
   Never force-push to upstream.

## Cutting a rolling release

Before each cut, compare upstream's highest rolling major with the major
recorded on fork master.

```sh
git ls-remote --heads --sort=version:refname upstream 'release-*.0.0-pre.*rc1' |
  cut -f2 | tail -n 1
git fetch fork refs/heads/master
git show FETCH_HEAD:.github/rolling-release-major
```

If upstream has moved to a new major, update `.github/rolling-release-major`
on fork master before cutting the branch. The publication workflow reads that
file from the release commit so retries use the same version.

For example, upstream's `release-11.0.0-pre.20261206.2rc1` uses major 11
while its `MODULE.bazel` still says `10.0.0-prerelease`. Leave `MODULE.bazel`
unchanged. Stamping that build as a 10.x rolling release makes
`bazel_features` report that `watch` cannot accept multiple paths.

Use today's date in America/New_York. Check existing fork branches, tags,
and releases. Pick the next unused positive revision for that date.

| Name | First release on December 25, 2026 |
| --- | --- |
| Branch | `release-11.0.0-pre.20261225.1rc1` |
| GitHub tag, release name, and `--embed_label` | `11.0.0-pre.20261225.1` |
| Consumer `.bazelversion` or `USE_BAZEL_VERSION` | `hermeticbuild/11.0.0-pre.20261225.1` |
| Bazelisk URL | `https://github.com/hermeticbuild/bazel/releases/download/11.0.0-pre.20261225.1/bazel-11.0.0-pre.20261225.1-<os>-<arch>[.exe]` |

Use `rc1` only in the branch name. Keep the rolling version free of fork
suffixes so Bazelisk accepts it and `bazel_features` compares it correctly.

Cut from the exact pushed master commit. For the example above, run

```sh
git fetch fork refs/heads/master
branch=refs/heads/release-11.0.0-pre.20261225.1rc1
git push --force-with-lease="$branch:" fork "FETCH_HEAD:$branch"
```

The empty lease rejects the push if the release branch already exists.

The dated branch push starts `.github/workflows/build-and-publish-bazel.yml`.
A push to `master` does not publish. `.github/scripts/bazel-release-tag.sh`
must derive the exact tag from the branch and reject a mismatched manual
`release_tag`. The workflow builds Linux and Windows for x86_64 and ARM64,
and macOS for Apple Silicon only. It verifies and attests each binary listed
in `.github/scripts/bazel-release-binaries.sh`. Publication requires all
five builds and the release regressions to pass.

If GitHub repeatedly cancels the macOS ARM64 job before assigning a
`macos-26` runner, dispatch the same workflow from the dated branch with
`macos_arm64_runner=macos-15`. Both runners check the binary's macOS 11
deployment target.

Check the Actions run against the exact source SHA. After publication, use the
GitHub API to verify the release tag points to that SHA, the release is
published and immutable, and all 15 assets exist (five binaries, five SHA256
files, five attestation files). Verify Bazelisk downloads the fork binary and
reports the exact rolling version. Do not overwrite a published release or
move its tag. For a second release on the same date, increment the revision.

# Bazel Codebase Guide for Gemini

Welcome to the Bazel repository. This document provides essential context and
workflows for working with the Bazel codebase.

## 🏗️ Building & Running Bazel

To build Bazel from source, use a pre-installed `bazel` or `bazelisk` binary.

*   **Fast Iteration Build (Recommended):** `bazel build //src:bazel-dev`
*   **Standard Build:** `bazel build //src:bazel`

### ⚡ Performance Tips

*   **Remote Execution:** If you have access to a Remote Build Execution (RBE)
cluster, use `--config=remote` to significantly speed up your builds:
    ```bash
    bazel build --config=remote //src:bazel-dev
    ```

### 🔄 Iterative Development Workflow

To test changes safely without interfering with your primary workspace,
use a separate binary and output base:

1.  **Build and Copy:**
    ```bash
    bazel build //src:bazel-dev && cp bazel-bin/src/bazel-dev /tmp/bazel
    ```
2.  **Run commands:**
    ```bash
    /tmp/bazel --output_base=/tmp/ob-dev <command>
    ```

**Note:** Using a custom `--output_base` (e.g., `/tmp/ob-dev`) is crucial to
avoid locking your main workspace server and ensures your development
environment remains isolated.

## 🧪 Testing

Tests are located primarily in `src/test`.

### Finding Relevant Tests
If you modify a file, find tests that transitively depend on it:
```bash
bazel query "rdeps(//src/test/..., path/to/file.java)"
```

### Running Tests

*   **Unit Tests:** Typically `java_test` targets.
*   **Integration Tests:**
    *   Java-based: Subclasses of `BuildIntegrationTestCase`.
    *   Shell-based: Located in `src/test/shell`, using a bash test framework.

## 📜 Architecture & Codebase

Bazel uses a **Client/Server** architecture. The client (C++) is a lightweight
wrapper that starts and communicates with a long-lived Java server.

*   **Skyframe:** The incremental evaluation framework. Most core logic is
implemented as `SkyFunction`s evaluating `SkyKey`s into `SkyValue`s.
*   **Starlark:** The configuration language used for `BUILD` and `.bzl` files.
*   **Loading/Analysis/Execution:** The three phases of a Bazel command.

For architectural details or introspection capabilities,
see: `docs/contribute/codebase.mdx`

## 🧹 Linting & Formatting

*   **Java:** Follows Google Java Style.
*   **Starlark:** Use `buildifier` for `BUILD` and `.bzl` files.
