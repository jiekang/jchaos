## Backport of JDK-8212345: Fix memory leak in HashMap

* **Upstream commit:** https://github.com/openjdk/jdk/commit/0123456789abcdef0123456789abcdef01234567
* **JBS bug:** https://bugs.openjdk.org/browse/JDK-8212345
* **Verdict:** ACCEPT
* **Security:** Yes (cpu-security)

### Triage Rationale
Clean backport applies to JDK 11 with minor import adjustments.

<!-- jchaos:v1 {"bug_id":"JDK-8212345","commit":"0123456789abcdef0123456789abcdef01234567"} -->