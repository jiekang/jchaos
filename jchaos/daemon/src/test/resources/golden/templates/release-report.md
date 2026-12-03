# Release jdk-11.0.34-ga

* **Base commit:** `0123456789abcdef0123456789abcdef01234567`
* **Previous release:** `jdk-11.0.33-ga`

## Verification Summary
make images and java -version verified cleanly. All GitHub Actions sanity checks passed.

## Included Backports (2)
* JDK-8212345: Fix memory leak in HashMap
* JDK-8212348: Security fix for TLS session resumption

<!-- jchaos:v1 {"release":"jdk-11.0.34-ga","issue":"report"} -->