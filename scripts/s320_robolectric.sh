#!/usr/bin/env bash
# Populate Robolectric's standard local Maven cache before starting parallel Android workers.
set -euo pipefail
for version in 16-robolectric-13921718-i7 15-robolectric-13954326-i7; do
  path="org/robolectric/android-all-instrumented/$version"
  mkdir -p "$HOME/.m2/repository/$path"
  cd "$HOME/.m2/repository/$path"
  for ext in pom jar; do
    file="android-all-instrumented-$version.$ext"
    fetch() {
      for mirror in https://maven-central.storage-download.googleapis.com/maven2 https://repo.maven.apache.org/maven2 https://repo1.maven.org/maven2; do
        if curl -fsSL --max-time 150 "$mirror/$path/$1" -o "$1.partial"; then
          mv "$1.partial" "$1"
          return
        fi
      done
      return 1
    }
    fetch "$file.sha512"
    hash=$(awk 'NR==1 {print $1}' "$file.sha512")
    [[ $hash =~ ^[a-fA-F0-9]{128}$ ]]
    if ! echo "$hash  $file" | sha512sum -c - --status 2>/dev/null; then fetch "$file"; fi
    echo "$hash  $file" | sha512sum -c -
  done
done
