# Versions and compatibility

Zyn's versions are numbered `MAJOR.MINOR.PATCH`, like `1.4.2`. `zyn --version` says which one you have, and `zyn upgrade` moves to the newest (or `zyn upgrade 1.4.2` to that one).

## The promise

From 1.0 on, a program that works with a version of Zyn keeps working with every later version that has the same major number. Upgrading from 1.2 to 1.9 needs no changes to your code, your `build.zyn` or the commands in your scripts. Breaking changes wait for 2.0.

That covers:

- **The language**: its syntax and what programs mean. Code that compiles keeps compiling, and keeps doing the same thing.
- **The standard library**: the public functions, types and modules of `std`. None is removed or renamed, and none changes in a way that breaks code calling it. New functions, new optional parameters (with defaults), new types and new modules can come in any minor version.
- **The command line**: the commands, their options and their exit codes. New commands and options can be added.
- **Projects**: what `build.zyn` can say, and the files Zyn writes, like `zyn.lock`. A newer Zyn reads what an older one wrote.
- **Error codes**: a code like `Z0201` keeps its meaning (see [Error codes](error-codes.md)).
- **The three ways to run**: what a program prints with `zyn run`, on the JVM, and as a native executable stays the same.

## What can change in a minor version

Some things get better in minor versions, so they aren't part of the promise:

- **Warnings and hints.** A new version can warn about more things. Warnings never stop a program, except in [strict mode](projects.md#strict-mode), which you opt into: a strict build can fail after an upgrade until the new warnings are dealt with.
- **The wording of messages**: errors, warnings, `--help`, and `zyn explain`. Their codes stay, but scripts shouldn't match their text.
- **`zyn fmt`'s output.** Formatting rules can change in minor versions (never in patch versions), so formatting code again after an upgrade can change it.
- **What Zyn generates**: the C code, the JVM classes and their names, and anything whose name starts with `__`. Don't rely on them.
- **Speed and memory use**, and the versions of what Zyn bundles or downloads (Zig for native builds, mbedTLS for HTTPS).
- **Bugs.** When Zyn does something that's clearly wrong (a crash, a wrong result, something the docs say it doesn't do), fixing it isn't a breaking change, even if a program relied on it.

Patch versions (`1.4.1` → `1.4.2`) only fix bugs.

## Deprecation

Before something is removed in a major version, it's [deprecated](functions.md#deprecating) in a minor version first: it keeps working, with a warning that says what to use instead, and editors strike it out. It stays until the next major version at the earliest, so there's always at least one version where both the old way and the new one work.

## Before 1.0

Versions before 1.0 (`0.x`) make no promise: anything can change from one version to the next. The [changelog](https://github.com/Zynvie/zyn-lang/blob/main/CHANGELOG.md) lists what did.

## Platforms

Each version comes as `zyn` for Linux, macOS and Windows, on x86_64 and arm64. Building for the JVM needs a JDK 21 or newer, and the jars run on Java 21 or newer (or on the older version a [`java` block](projects.md#java) names). Native executables are built for five of the six: all but Windows on arm64.
