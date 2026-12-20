# hermeticbuild/bazel

> [!WARNING]
> **Do not use this fork or its prebuilts to build your projects.**
> For day-to-day development and CI,
> [install an official Bazel release](https://bazel.build/install).

We use this experimental fork of [Bazel](https://github.com/bazelbuild/bazel)
to measure performance and develop features for upstream review. The dated
prebuilts let us reproduce experiments. We regularly rebase `master`, and
flags, APIs, and defaults can change or disappear between releases.

## Experimental Reggie regex engine

This fork uses Java's regex engine by default. To opt into the Reggie experiment,
pass the following startup option before the command:

```sh
bazel --host_jvm_args=-Dbazel.experimental.reggie=true query 'filter("foo", //...)'
```

Remove the option to return to the default. The setting is fixed at Bazel server
startup. Unsupported expressions and inputs fall back to Java; capture
extraction, replacement, and splitting still use Java.
