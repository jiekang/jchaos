# JDK 11 Compatibility Checklist

Used by `backport-reviewer` (and by `backport-author` when adapting code). The upstream commit comes from a newer
tree, so check every added or changed line against this list. Confirm API existence in the actual tree, for example
`grep -rn "boolean isBlank" src/java.base/share/classes/java/lang/String.java`, instead of relying on memory.

## Java language (source level 11)

Not available in JDK 11, rewrite using older constructs:

| Feature | Introduced | Rewrite as |
|---------|-----------|------------|
| Switch expressions (`->`, `yield`) | 14 | Classic `switch` statement with `break` and a local variable |
| Text blocks (`"""`) | 15 | String concatenation with `\n` |
| Records | 16 | Final class with fields, constructor, accessors, `equals`, `hashCode`, `toString` |
| Pattern matching for `instanceof` | 16 | `instanceof` followed by an explicit cast |
| Sealed classes and interfaces | 17 | Plain classes, with package-private constructors where needed |
| Pattern matching in `switch`, record patterns | 21 | `if`/`else` chains with casts |

`var` in local variables (10) and in lambda parameters (11) is available.

## Library APIs (`java.base` and others)

Common additions after 11 that backports pull in by accident. This list is not exhaustive, so always verify.

| API | Since | Notes |
|-----|-------|-------|
| `Stream.toList()` | 16 | Use `collect(Collectors.toList())` |
| `Stream.mapMulti` | 16 | Use `flatMap` (`takeWhile` and `dropWhile` exist since 9 and are available) |
| `String.formatted`, `stripIndent`, `translateEscapes` | 15 | Use `String.format` |
| `String.indent`, `transform` | 12 | Write a helper |
| `Collectors.teeing` | 12 | Two passes or a custom collector |
| `Files.mismatch` | 12 | Compare manually |
| `HexFormat` | 17 | Manual hex conversion |
| `RandomGenerator`, `RandomGeneratorFactory` | 17 | `java.util.Random` |
| `Math.clamp` | 21 | `Math.min(Math.max(...))` |
| `List.getFirst`, `getLast`, `reversed` (sequenced collections) | 21 | Index access |
| `Thread.ofVirtual`, structured concurrency | 21 | Platform threads |
| `Optional.isEmpty` | 11 | Available |
| `Optional.stream`, `ifPresentOrElse`, `or` | 9 | Available |
| `List.of`, `Set.of`, `Map.of`, `Map.entry` | 9 | Available |
| `InputStream.readAllBytes`, `transferTo` | 9, 9 | Available |
| `ProcessHandle` | 9 | Available |
| `java.net.http.HttpClient` | 11 | Available |

## Runtime and platform

* Removed or changed since 11, so code written against a newer JDK may assume them: `SecurityManager` deprecation
  (17) changes and the removal of Nashorn (15) and Pack200 (14). Upstream fixes in such areas may not apply to 11 at all.
* Garbage-collector and JIT flags: a test or fix may reference options that do not exist in 11
  (`-XX:+UseZGC` is experimental in 11 and needs `-XX:+UnlockExperimentalVMOptions`, and generational ZGC does not
  exist). Verify Shenandoah-related options against this tree before accepting them.
* JFR and NMT options changed names between releases. Check `-XX:` and `-Xlog:` tags against `src/hotspot`.
* Module system: some packages moved between modules. Check `module-info.java` `exports` and `requires` for the
  module being changed.
* Test infrastructure: tests may use `jdk.test.lib` helpers that were added later (for example newer `Utils` or
  `ProcessTools` methods). Confirm the helper exists under `test/lib`, and otherwise backport the minimum helper
  change with the test, or flag it for the author.

## HotSpot and native code

* C++ language level: HotSpot in JDK 11 is written in a conservative C++98/03 style. Do not accept newer constructs
  (`auto`, `nullptr`, range-based `for`, `override`, `constexpr`, lambdas, `<atomic>`) unless the neighbouring files in
  this tree already use them. Follow the idioms of the surrounding code.
* Newer macros and utilities (`DEBUG_ONLY` changes, `ConstantPool` helpers, newer logging tags, `NONCOPYABLE`) may not
  exist. `grep` for the definition.
* Platform files: a fix to `os_linux.cpp` may also need the matching change in other `os_*` or `cpu` directories
  that exist in JDK 11. Check for files that JDK 11 splits differently.

## Build system and files

* `make/` and `.jcheck/conf` conventions differ across releases. Do not change build files unless the upstream fix
  requires it and the file exists in the tree.
* Never add `.github/` changes, new executables, or symlinks. Binary files only if upstream added them.

## Review hint

When a hunk fails to compile on JDK 11, the right fix is usually small and local (an explicit cast, a classic switch,
a loop). A fix that needs a new helper class, a changed public API, or edits across many files is a sign that the
backport depends on prerequisites. In that case the author reports `CANNOT_BACKPORT` and the reviewer reports `REJECT`.
