#!/usr/bin/env bash
# Una sola build alla volta (anche tra copie diverse del progetto) per non saturare la RAM.
cd "$(dirname "$0")"
root="${AUTODROID_ROOT:-$PWD}"; tc="$root/.toolchain"
export JAVA_HOME="$tc/jdk" ANDROID_HOME="$tc/sdk" GRADLE_USER_HOME="$tc/gradle" ANDROID_USER_HOME="$tc/android"
exec flock "$tc/build.lock" ./gradlew --console=plain -q "$@"
