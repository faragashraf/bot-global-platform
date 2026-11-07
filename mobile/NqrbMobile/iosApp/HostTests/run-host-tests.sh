#!/bin/sh
set -eu
cd "$(dirname "$0")/../../../.."
# Offline, synthetic fixtures only. No Gradle, signing, devices or network.
NQRB_SWIFT_ROOT=${DEVELOPER_DIR:-/Applications/Xcode-27.0.0.app/Contents/Developer}
NQRB_SDK_SOURCE=${NQRB_SIGNALR_SOURCE:-/Users/ashraffarag/Repo/.repo-organization/nqrb-ios-local/DerivedData-iPhone/SourcePackages/checkouts/signalr-client-swift/Sources/SignalRClient}
NQRB_OUT=$(mktemp -d /private/tmp/nqrb-host-tests.XXXXXX)
if [ "${NQRB_KEEP_HOST_ARTIFACTS:-0}" = 1 ]; then
    echo "HOST_ARTIFACTS $NQRB_OUT"
else
    trap 'rm -rf "$NQRB_OUT"' EXIT
fi
NQRB_SWIFTC="$NQRB_SWIFT_ROOT/Toolchains/XcodeDefault.xctoolchain/usr/bin/swiftc"
NQRB_MACSDK="$NQRB_SWIFT_ROOT/Platforms/MacOSX.platform/Developer/SDKs/MacOSX.sdk"
NQRB_APP=mobile/NqrbMobile/iosApp/NqrbIOS/App
NQRB_TESTS=mobile/NqrbMobile/iosApp/HostTests
"$NQRB_SWIFTC" -swift-version 5 -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbOutgoingStartObligation.swift" "$NQRB_TESTS/OutgoingStartRegression.swift" -o "$NQRB_OUT/outgoing-start"
"$NQRB_OUT/outgoing-start"
"$NQRB_SWIFTC" -swift-version 5 -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbChatDisk.swift" "$NQRB_TESTS/ChatDiskRegression.swift" -o "$NQRB_OUT/chat-disk"
python3 - "$NQRB_OUT/fixture.m4a" <<'PY'
import base64,re,sys
from pathlib import Path
source=Path('mobile/shared/src/commonTest/kotlin/com/botglobal/mobile/platform/chat/ChatVoiceDurationTests.kt').read_text()
fixture=source.split('internal object ChatAacFixture',1)[1]
encoded=''.join(re.findall(r'"([A-Za-z0-9+/=]+)"',fixture.split('Base64.decode(',1)[1]))
Path(sys.argv[1]).write_bytes(base64.b64decode(encoded))
PY
"$NQRB_OUT/chat-disk" "$NQRB_OUT/fixture.m4a"
"$NQRB_SWIFTC" -swift-version 5 -D NQRB_WIRE_HARNESS -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_SDK_SOURCE/SignalRError.swift" "$NQRB_APP/NqrbAudioOwnership.swift" "$NQRB_TESTS/AudioOwnershipRegression.swift" -o "$NQRB_OUT/audio-owner"
"$NQRB_OUT/audio-owner"
# Compile the actual pinned SDK parser files in the harness module, unchanged.
"$NQRB_SWIFTC" -swift-version 5 -D NQRB_WIRE_HARNESS -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_SDK_SOURCE/SignalRError.swift" "$NQRB_SDK_SOURCE/TransferFormat.swift" "$NQRB_SDK_SOURCE/InvocationBinder.swift" \
    "$NQRB_SDK_SOURCE/Protocols/HubProtocol.swift" "$NQRB_SDK_SOURCE/Protocols/HubMessage.swift" \
    "$NQRB_SDK_SOURCE/Protocols/MessageType.swift" "$NQRB_SDK_SOURCE/Protocols/TextMessageFormat.swift" \
    "$NQRB_SDK_SOURCE/Protocols/JsonHubProtocol.swift" "$NQRB_APP/NqrbCallingWire.swift" \
    "$NQRB_TESTS/SignalRBatchRegression.swift" -o "$NQRB_OUT/signalr-batch"
"$NQRB_OUT/signalr-batch"
# Rebuild actual production chunks on EVERY invocation. Unique declarations and
# exact byte hashes fail closed on source drift/ambiguous extraction. Boundary
# fixtures live in the approved regression file; no old /tmp dependency.
python3 - "$NQRB_OUT" <<'PY'
import hashlib,json,sys
from pathlib import Path
out=Path(sys.argv[1]); app=Path('mobile/NqrbMobile/iosApp/NqrbIOS/App')
tests=Path('mobile/NqrbMobile/iosApp/HostTests/AudioOwnershipRegression.swift').read_text()
calling=(app/'NqrbNativeCalling.swift').read_text(); ownership=(app/'NqrbAudioOwnership.swift').read_text()
proof={}
def chunk(source,start,end,label):
    assert source.count(start)==1,(label,'missing/ambiguous start')
    assert source.count(end)==1,(label,'missing/ambiguous end')
    a=source.index(start); b=source.index(end,a); value=source[a:b]
    proof[label]={'sha256':hashlib.sha256(value.encode()).hexdigest(),'bytes':len(value.encode()),'verbatim':True}
    return value
def fixture(start,end): return chunk(tests,start,end,start)
tail=calling[calling.index('private enum NqrbAudioDiagnostics'):]
assert hashlib.sha256(tail.encode()).hexdigest()=='ada862fd2a24128854309490fd78c17169029dbab57f77c96be5486269cd1cd6'
proof['immutable_tail']={'sha256':hashlib.sha256(tail.encode()).hexdigest(),'bytes':len(tail.encode()),'verbatim':True}
peer=fixture('// BEGIN CALL BOUNDARIES','// END CALL PEER PREFIX')
peer+=chunk(calling,'    func startAudioDiagnostics(', '#if DEBUG\n    func requestAudioDiagnostics(', 'peer_diagnostics')
peer+=chunk(calling,'    func close() {','    private func serialized<T>', 'peer_close')+'}\n'
host=fixture('// BEGIN CALL HOST PREFIX','// END CALL HOST PREFIX')
host+=chunk(calling,'    // BEGIN AUDIO ADMISSION STATE','    // END AUDIO ADMISSION STATE','admission_state')
host+=chunk(calling,'    func sceneBecameActive()', '    func connect(', 'actual_scene_lifecycle')
host+=chunk(calling,'    func disconnect(', '    func beginOutgoingStart(', 'actual_disconnect')
host+=chunk(calling,'    func createMediaPeer(', '    func setMediaMuted(', 'media_lifecycle')
host+=chunk(calling,'    func startAudio(', '    private func register(connection:', 'audio_commands')
host+=chunk(calling,'    @objc private func audioRouteChanged()', '    private func audioSnapshot()', 'actual_observers_and_guards')+'}\n'
completion=chunk(calling,'final class NativeCompletion:', 'private final class NqrbWebRTCPeer:', 'completion')
(out/'actual-call.swift').write_text(peer+host+completion+tail+fixture('// BEGIN CALL TESTS','// END CALL TESTS'))
adapter=chunk(ownership,'private final class NqrbRTCSessionGateway:', '// BEGIN SYSTEM AUDIO GATEWAY', 'actual_adapter')
(out/'actual-adapter.swift').write_text(fixture('// BEGIN ADAPTER BOUNDARIES','// END ADAPTER BOUNDARIES')+adapter)
proof['actual_chat_media']={'sha256':hashlib.sha256((app/'NqrbChatMedia.swift').read_bytes()).hexdigest(),'verbatim':True}
proof['actual_disk']={'sha256':hashlib.sha256((app/'NqrbChatDisk.swift').read_bytes()).hexdigest(),'verbatim':True}
coordinator=(app/'NqrbVoipCoordinator.swift').read_text()
start='final class NqrbVoipCoordinator: NSObject, PKPushRegistryDelegate, CXProviderDelegate, NqrbIosVoipEvents {'
assert coordinator.count(start)==1 and coordinator.endswith('#endif\n')
adapter=coordinator[coordinator.index(start):-len('#endif\n')]
(out/'actual-voip-coordinator.swift').write_text('import Foundation\n'+adapter)
proof['actual_voip_coordinator']={'source_sha256':hashlib.sha256(coordinator.encode()).hexdigest(),
    'sha256':hashlib.sha256(adapter.encode()).hexdigest(),'bytes':len(adapter.encode()),'verbatim':True}
print('EXTRACTION_PROOF '+json.dumps(proof,sort_keys=True))
PY
"$NQRB_SWIFTC" -swift-version 5 -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbAudioOwnership.swift" "$NQRB_OUT/actual-adapter.swift" -o "$NQRB_OUT/actual-adapter"
"$NQRB_OUT/actual-adapter"
"$NQRB_SWIFTC" -swift-version 5 -D NQRB_MEDIA_HARNESS -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbAudioOwnership.swift" "$NQRB_APP/NqrbChatMedia.swift" "$NQRB_APP/NqrbChatDisk.swift" "$NQRB_TESTS/AudioOwnershipRegression.swift" -o "$NQRB_OUT/actual-media"
"$NQRB_OUT/actual-media" "$NQRB_OUT/fixture.m4a"
"$NQRB_SWIFTC" -swift-version 5 -D DEBUG -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbAudioOwnership.swift" "$NQRB_APP/NqrbOutgoingStartObligation.swift" "$NQRB_OUT/actual-call.swift" -o "$NQRB_OUT/actual-call"
NQRB_AUDIO_DIAGNOSTICS=0 "$NQRB_OUT/actual-call" --diagnostic-gate
NQRB_AUDIO_DIAGNOSTICS=1 "$NQRB_OUT/actual-call" --diagnostic-gate
"$NQRB_SWIFTC" -swift-version 5 -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbAudioOwnership.swift" "$NQRB_APP/NqrbOutgoingStartObligation.swift" "$NQRB_OUT/actual-call.swift" -o "$NQRB_OUT/actual-call-release"
NQRB_AUDIO_DIAGNOSTICS=1 "$NQRB_OUT/actual-call-release"
# A pipe is intentional: actual immutable output accepts only a bounded
# nonblocking FIFO/socket. A regular log file would correctly disable sampling.
mkfifo "$NQRB_OUT/diagnostics-pipe"
cat "$NQRB_OUT/diagnostics-pipe" &
NQRB_READER=$!
if NQRB_AUDIO_DIAGNOSTICS=1 "$NQRB_OUT/actual-call" > "$NQRB_OUT/diagnostics-pipe"; then NQRB_CALL_STATUS=0; else NQRB_CALL_STATUS=$?; fi
wait "$NQRB_READER"
test "$NQRB_CALL_STATUS" -eq 0
"$NQRB_SWIFTC" -swift-version 5 -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbAudioOwnership.swift" "$NQRB_APP/NqrbVoipCoordinator.swift" "$NQRB_TESTS/VoipCoordinatorRegression.swift" -o "$NQRB_OUT/voip"
"$NQRB_OUT/voip"
"$NQRB_SWIFTC" -swift-version 5 -D NQRB_VOIP_ADAPTER_HARNESS -sdk "$NQRB_MACSDK" -target arm64-apple-macosx14.0 -module-cache-path "$NQRB_OUT/cache" \
    "$NQRB_APP/NqrbVoipCoordinator.swift" "$NQRB_TESTS/VoipCoordinatorRegression.swift" "$NQRB_OUT/actual-voip-coordinator.swift" -o "$NQRB_OUT/voip-adapter"
"$NQRB_OUT/voip-adapter"
# Keep the native decoder gate mandatory. Run all independent VoIP regressions
# before it so an unavailable host codec does not hide their actual result.
"$NQRB_OUT/chat-disk" "$NQRB_OUT/fixture.m4a" --native-decoder
