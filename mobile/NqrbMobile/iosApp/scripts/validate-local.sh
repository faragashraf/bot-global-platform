#!/usr/bin/env sh
set -eu

cd "$(dirname "$0")/.."

if ! xcodebuild -version >/dev/null 2>&1; then
  for candidate in \
    "/Applications/Xcode.app/Contents/Developer" \
    "$HOME/Applications/Xcode.app/Contents/Developer" \
    "$HOME/Applications/Xcode-27.0.app/Contents/Developer"
  do
    if [ -x "$candidate/usr/bin/xcodebuild" ]; then
      export DEVELOPER_DIR="$candidate"
      break
    fi
  done
fi

if ! xcodebuild -version >/dev/null 2>&1; then
  echo "Xcode is required for iOS simulator/device builds. Install Xcode and either select it with xcode-select or set DEVELOPER_DIR to Xcode.app/Contents/Developer." >&2
  exit 72
fi

xcodebuild \
  -project NqrbIOS.xcodeproj \
  -scheme NqrbIOS \
  -configuration Debug \
  -destination 'generic/platform=iOS Simulator' \
  build
