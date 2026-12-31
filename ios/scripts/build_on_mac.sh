#!/usr/bin/env bash
# Syncs ios/ (based on anomalyco/hex + Samsung One UI enhancements) to savio-mac,
# generates HEXMobile.xcodeproj via XcodeGen, and builds/tests/packages an arm64 IPA.
#
#   scripts/build_on_mac.sh             build simulator app + keyboard extension
#   scripts/build_on_mac.sh --signed    ad-hoc signed simulator build (enables App Group)
#   scripts/build_on_mac.sh --test      run HEXMobileTests (optional --only-testing <spec>)
#   scripts/build_on_mac.sh --ipa       build unsigned Release arm64 IPA -> artifacts/hex-keyboard-ios.ipa
#   scripts/build_on_mac.sh --generate  sync and generate Xcode project only
set -euo pipefail

HOST="${HEX_MAC_HOST:-savio-mac}"
SIMULATOR_ID="${HEX_SIMULATOR_ID:-50AA0438-EEA7-4080-9140-B36739C018B2}" # iPad Pro 11-inch (M5)
REMOTE_DIR="hex-ios-upstream-build"
IOS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IPA_OUT="${HEX_IPA_OUT:-$IOS_DIR/../artifacts/hex-keyboard-ios.ipa}"

action=build
signed=no
only_testing=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --test) action=test ;;
    --ipa) action=ipa ;;
    --signed) signed=yes ;;
    --generate) action=generate ;;
    --only-testing) shift; only_testing="${1:-}" ;;
    -h | --help) sed -n '2,9s/^# \{0,1\}//p' "${BASH_SOURCE[0]}"; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

echo "==> Syncing ios/ to $HOST:~/$REMOTE_DIR/"
rsync -az --delete \
  --exclude '/HEXMobile.xcodeproj/' \
  --exclude '/DerivedData/' \
  --exclude '/DerivedData-Device/' \
  --exclude '/dist/' \
  --exclude '/xcodebuild.log' \
  --exclude '.DS_Store' \
  "$IOS_DIR/" "$HOST:$REMOTE_DIR/"

ssh "$HOST" bash -s -- "$REMOTE_DIR" "$action" "$SIMULATOR_ID" "$signed" "$only_testing" <<'REMOTE'
set -euo pipefail
export PATH="$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:$PATH"
cd "$HOME/$1"
action="$2"
simulator_id="$3"
signed="$4"
only_testing="${5:-}"

echo "==> Generating HEXMobile.xcodeproj via XcodeGen"
xcodegen generate --spec project.yml

# Keep SwiftPM's Package.resolved pinned next to the generated workspace
mkdir -p HEXMobile.xcodeproj/project.xcworkspace/xcshareddata/swiftpm
cp Package.resolved HEXMobile.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved

[[ "$action" == generate ]] && exit 0

if [[ "$action" == ipa ]]; then
  echo "==> xcodebuild Release (iphoneos arm64) (full log: ~/$1/xcodebuild.log)"
  status=0
  xcodebuild \
    -project HEXMobile.xcodeproj \
    -scheme HEXMobile \
    -sdk iphoneos \
    -configuration Release \
    -destination "generic/platform=iOS" \
    -derivedDataPath DerivedData-Device \
    -clonedSourcePackagesDirPath "$HOME/hex-spm-cache" \
    CODE_SIGNING_ALLOWED=NO \
    CODE_SIGNING_REQUIRED=NO \
    CODE_SIGN_IDENTITY="" \
    CODE_SIGN_STYLE=Manual \
    DEVELOPMENT_TEAM="" \
    build < /dev/null > xcodebuild.log 2>&1 || status=$?

  grep -E '(error|warning): |\*\* .* \*\*' xcodebuild.log |
    grep -v appintentsmetadataprocessor | head -n 40 || true
  if [[ "$status" -ne 0 ]]; then
    echo "==> xcodebuild failed ($status). Tail:" >&2
    tail -n 40 xcodebuild.log >&2
    exit "$status"
  fi

  APP_PATH="DerivedData-Device/Build/Products/Release-iphoneos/HEX.app"
  if [[ ! -d "$APP_PATH/PlugIns/HEXKeyboard.appex" ]]; then
    echo "Embedded HEXKeyboard.appex missing from $APP_PATH" >&2
    exit 1
  fi

  rm -rf dist
  mkdir -p dist/Payload
  cp -R "$APP_PATH" dist/Payload/
  (cd dist && /usr/bin/zip -qry hex-keyboard-ios.ipa Payload)
  echo "==> Built arm64 IPA:"
  file dist/Payload/HEX.app/HEX dist/Payload/HEX.app/PlugIns/HEXKeyboard.appex/HEXKeyboard
  ls -lh dist/hex-keyboard-ios.ipa
  exit 0
fi

signing=(CODE_SIGNING_ALLOWED=NO)
[[ "$signed" == yes ]] && signing=(CODE_SIGN_IDENTITY=- CODE_SIGNING_REQUIRED=NO CODE_SIGN_STYLE=Manual DEVELOPMENT_TEAM="")

options=()
if [[ "$action" == test ]]; then
  options=(-parallel-testing-enabled NO -collect-test-diagnostics never)
  [[ -n "$only_testing" ]] && options+=(-only-testing:"$only_testing")
fi

echo "==> xcodebuild $action (full log: ~/$1/xcodebuild.log)"
status=0
xcodebuild \
  -project HEXMobile.xcodeproj \
  -scheme HEXMobile \
  -sdk iphonesimulator \
  -destination "id=$simulator_id" \
  -derivedDataPath DerivedData \
  -clonedSourcePackagesDirPath "$HOME/hex-spm-cache" \
  ${options[@]+"${options[@]}"} \
  "${signing[@]}" \
  "$action" < /dev/null > xcodebuild.log 2>&1 || status=$?

grep -E 'error: |^Test Case .*(passed|failed)|Executed [0-9]+ test|\*\* .* \*\*' xcodebuild.log | head -n 60 || true
if [[ "$status" -ne 0 ]]; then
  echo "==> xcodebuild failed ($status). Tail:" >&2
  tail -n 40 xcodebuild.log >&2
fi
exit "$status"
REMOTE

if [[ "$action" == ipa ]]; then
  mkdir -p "$(dirname "$IPA_OUT")"
  scp -q "$HOST:$REMOTE_DIR/dist/hex-keyboard-ios.ipa" "$IPA_OUT"
  echo "==> Saved IPA to $IPA_OUT"
  ls -lh "$IPA_OUT"
fi
