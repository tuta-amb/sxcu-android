#!/usr/bin/env bash
set -euo pipefail
sdk="$RUNNER_TEMP/sxcu-sdk"
archive="$RUNNER_TEMP/android-command-line.zip"
curl -fSL --retry 3 https://dl.google.com/android/repository/commandlinetools-linux-17093898_latest.zip -o "$archive"
echo "c71a5ad028f8cd0ed744b0876beb0007f93d082a7ba3e215685bb2b6420da9d3  $archive" | sha256sum --check
mkdir -p "$sdk/cmdline-tools"
unzip -q "$archive" -d "$sdk/cmdline-tools"
mv "$sdk/cmdline-tools/cmdline-tools" "$sdk/cmdline-tools/latest"
# Feed the prompts, while preserving sdkmanager's status rather than yes's SIGPIPE.
set +o pipefail
yes | "$sdk/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$sdk" 'platforms;android-37.1' 'build-tools;37.0.0' 'platform-tools'
set -o pipefail
printf 'ANDROID_HOME=%s\nANDROID_SDK_ROOT=%s\n' "$sdk" "$sdk" >> "$GITHUB_ENV"
printf '%s\n%s\n' "$sdk/cmdline-tools/latest/bin" "$sdk/platform-tools" >> "$GITHUB_PATH"
