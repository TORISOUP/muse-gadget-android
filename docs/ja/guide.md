# 開発ガイド

[muse-gadget-android](../../README.md) の使い方をまとめたガイドです。Meta 公式プロトコル仕様の要約は [protocol-spec.md](protocol-spec.md)、`v0.1.0` 以降の API 変更点と通話例は [../migration.md](../migration.md)、相互運用テストや JNI 再生成手順は [../muse-protocol-scope.md](../muse-protocol-scope.md) を参照してください。

## 1. ペアリングと状態保存

### 保存先（`GadgetStateStore`）

- アプリ専用のバックアップ対象外ディレクトリを渡します（例：`GadgetStateStore(File(context.noBackupFilesDir, "muse"))`、アプリ側 `AndroidManifest.xml` でも `android:allowBackup="false"` を推奨）。
- 保存内容はアプリ領域内のファイルです。利用者間で共有したりログへ出力したりしないでください。同じ保存先ディレクトリには同一の `GadgetStateStore` インスタンスを使用します。
- 通話中に毎フレーム走る所有者確認（`loadPairing()` / `pairingMatchesOwner()`）は、ファイル属性が変わらない限りメモリキャッシュで高速に応答し、更新・解除・外部置換時は即座に再読込します。

### BLE ペアリング（`AndroidBlePairingServer`）

- Bluetooth が有効で BLE Peripheral アドバタイズに対応した端末が必要です。Android 12（API 31）以降では `BLUETOOTH_CONNECT` と `BLUETOOTH_ADVERTISE` を実行時に取得してください。
- 主アドバタイズパケット（`advData`）にセットアップ用 `SERVICE_UUID` とメーカーデータ（`0xFFFF`, `0x00`）を載せ、スキャン応答（`scanResp`）に一時変更した端末名（`MuseGadgetXXXXXX`）を載せます。元の端末名が空または変更不可の場合は名前を含めずにアドバタイズします。
- ペアリング試行ごとに新しいインスタンスを作成して `start()` を呼び、終了時は `stop()` を呼びます。既に有効な登録がある場合は `AlreadyPairedException` になります。再設定は利用者が明示操作したときだけ `start(force = true)` を使います。`start()` 時点では旧ペアリングは消えず、新ペアリングのコミット時に置き換わります。
- SDK トークン（`mgst_...`）を使う場合はペアリング開始前に `store.saveSdkToken(...)` を呼びます。

### ネットワーク確認と `WifiSetup`

- 既定の `ProvisioningMode.CURRENT_CONNECTION` は現在の接続で API 到達と VM 一覧を確認します。トークンのみ受け取る場合は `TOKENS_ONLY` を指定します。
- アプリ側で Wi-Fi 接続まで行う場合は `ProvisioningMode.CONFIGURE_WIFI` と `WifiSetup` を渡します。接続失敗時に `WifiSetup.failureReason()` で `WifiFailure` の定数（`NOT_FOUND`、`WRONG_PASSWORD`、`UNSUPPORTED_SECURITY`、`NO_IP`、`TIMEOUT`、`MUSE_UNREACHABLE`）を返すと、暗号化された `wifi_failed` ステータスの `reason` として Muse アプリへ通知されます。
- 単回使用リフレッシュトークンの更新には `store.refresh(pairing)`、休止中 VM の起動には `store.wake(pairing, vmId)` を使います。

## 2. 制御リンクとコマンド（`LinkSession` / `Command`）

ペアリング済み端末からサイドチャットに 1 件送信し、カスタムコマンドを公開する基本例です。

```kotlin
import jp.nuits.muse.protocol.*
import kotlinx.coroutines.*
import org.json.JSONObject

suspend fun ask(store: GadgetStateStore, thread: String, message: String): String =
    withContext(Dispatchers.IO) {
        val pairing = checkNotNull(store.loadPairing())
        val owner = pairing.pairingId
        val (vms, status) = MuseApi.fetchVmsWithStatus(
            pairing.accessToken, ServerHosts.apiRoot(pairing.apiUrlV2)
        )
        check(status == 200)
        val vm = checkNotNull(MuseApi.selectVm(vms, pairing.preferredVmId))
        val device = DeviceDescription(
            nodeId = pairing.nodeId,
            displayName = "Desk",
            version = "1.0",
            guide = "Use desk.read to read a label.",
        )
        val read = Command(
            name = "desk.read",
            description = "Read a label",
            required = mapOf("key" to Parameter(JsonType.STRING, "Label key")),
        ) { args ->
            JSONObject().put("label", args.getString("key"))
        }
        val link = LinkSession(
            noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
            vmId = MuseApi.vmSessionId(vm),
            vmAuthToken = vm.vmAuthToken,
            device = device,
            ownerGuard = { store.pairingMatchesOwner(owner) },
            commands = { listOf(read) },
            crashReports = store.crashReports,
        )
        val stop = CompletableDeferred<Unit>()
        val connection = launch { link.run(stop) }
        try {
            link.waitRegistered()
            link.chat(message, sessionId = thread).joinToString("\n") { it.text }
        } finally {
            stop.complete(Unit)
            connection.join()
        }
    }
```

### コマンド規約と `device.skills`

- コマンド名はドット区切りの小文字英数字と下線（各節は英字始まり、全体 64 文字以内）です。`system.`、`file.`、`device.`、`link.` は予約済みです。
- 公式 Skills 規則（名前 48 バイト以内、説明 UTF-8 300 バイト以内）を満たすかどうかは `Command.followsSkillRules` で確認できます。
- SDK は `device.health`（同時実行 4 枠内）に加え、`guide` 指定時の `device.guide` と、登録済みコマンド定義一覧を返す `device.skills`（`{"v":1,"skills":[...]}`、4 枠外で即時応答）を組み込みで処理します。
- 標準エラーコードは `CommandCodes`（`UNKNOWN_SKILL`、`INVALID_PARAMS`、`BUSY`、`UNSUPPORTED`、`FAILED`、`TIMEOUT`）に定義されています。未登録コマンドには `unknown_skill` を返します。
- ハンドラーから Muse へエラー理由を返す場合は `throw CommandFailure("busy", "Wait for playback", JSONObject().put("retry_ms", 500))` を使います。`CommandFailure.code` は個人情報等の混入を防ぐため `[a-z][a-z0-9_]{0,31}` のみ許可されます。その他の未捕捉例外のメッセージ本文はワイヤー上に送信しません。
- 常時接続を SDK に任せる場合は `GadgetService(store, device, commands = { listOf(read) })` をアプリのコルーチンで `run()` し、終了時に `stop()` を呼びます。
- 任意のクラッシュ報告（`CrashReports`）を使う場合は、サービス寿命を `store.crashReports.trackService { ... }` で囲み、`LinkSession` に `crashReports = store.crashReports`（または `GadgetService` に `reportCrashes = true`）を渡します。送信される `version` は最大 31 文字、`fault.cause` は例外単純クラス名の最大 47 文字（いずれも印字可能 ASCII）に制限されます。

## 3. チャットと添付

- `link.sendAndWait(ChatMessage.Text("こんにちは"), sessionId = thread)` は送信確認・途中応答・最終状態を `ChatResult` で返します。`ChatMessage.Image` と `ChatMessage.Voice`（最大 2 MiB）も送信できます。`sent == ChatSendState.UNKNOWN` は送信済みの可能性があるため自動再送しないでください。
- 複数端末の会話をリアルタイム表示する場合は `subscribeChat` と `LiveUsers` / `LiveReplies`、専用サイドチャットの複数ターン追跡には `ReplayScope` と `MuseTurn` を使います。
- 音声読み上げは `streamTts(messageId)` で MP3 ストリームを取得できます。

## 4. 音声通話・映像通話・ウェイクワード

- `RealtimeVoiceCall` と `RealtimeVideoCall` の `run` には `VoicePcmSource` と `VoicePcmSink` を渡します。実機通話では `AndroidMic24kCapture` と `AndroidPcm24kTrack`、ファイル入出力では `WavAudio` を使います。
- **自動レイテンシ実測**: `AndroidMic24kCapture` と `AndroidPcm24kTrack` は既定（`inputLatencyMs = null` / `outputLatencyMs = null`）で Android の `AudioTimestamp` から入出力遅延を実測し、半二重エコー抑止と終了時の再生ドレインに反映します（未対応端末では `0`、固定値の上書きも可能）。
- **16/24/48 kHz マイク自動判定と前処理**: `AndroidMic24kCapture` は初回フレーム読み取り時に録音を開始し、既定（`deviceRate = null`）ではその初回読み取り時に API 29+ の `nativeInputRate(audioSource)` と `captureRateFor(...)` から端末マイクのネイティブレート（16/24/48 kHz）を自動選択し、`16000` Hz 端末では広帯域（7.72 kHz）窓付き sinc リサンプラー（`Pcm16To24`）で高品質に 24 kHz へ変換します（Android OS 標準の線形補間によるウェイクワードスコア低下をアプリ側変更なしで自動回避できます）。また `audioSource`（既定 `VOICE_RECOGNITION`）、DC オフセットと低周波ノイズを除去する 1 次ハイパスフィルタ `highPassHz`（既定 `80.0` Hz、`0.0` で無効）、定常ノイズ床を監視して低感度マイクを最大 `+15.0` dB まで自動補正する `autoGain`（既定 `true`、実効値は `appliedGainDb`、通話発話判定の補正倍率は `autoGainScale` で参照可）、手動ソフトウェアゲイン `gainDb`（`-24.0..30.0` dB、増幅時はソフトリミッタ付き、開始前後とも動的変更可、単体クラス `MicPcmConditioner` も利用可）を備え、`nextCapturedFrame()` でリサンプル前の `nativePcm`（16/24/48 kHz）、通話用 `pcm24k`、録音終了時刻 `captureEndElapsedMs`、最も早い録音開始時刻 `earliestStartElapsedMs` を同時に取得できます。
- **BGM との音量系統分離**: `AndroidPcm24kTrack(usage = AudioAttributes.USAGE_VOICE_COMMUNICATION)` のように `AudioAttributes.USAGE_*` を変更でき（既定は `USAGE_ASSISTANT`）、アプリ内で BGM をダッキングしながら Muse の声だけ別ストリームで再生する拡張が可能です。OS が要求より小さい `AudioTrack` バッファを返した端末でも実バッファサイズから容量を計算し、一時的な満杯時は最大 40 ms 待機して通話を継続します。
- **無音終了タイマーと通話上限猶予**:
  - `CallSilenceTimer(CallSilenceConfig(initialTimeoutMs, normalTimeoutMs, questionTimeoutMs)) { seconds -> ... }` で初回・通常・質問後の無音待ち時間を調整できます（既定 7 秒 / 15 秒 / 30 秒）。無音計測は Muse の返答音声がスピーカーのバッファまで再生し終えてから（`VoicePlayback.replying` が `false` になってから）開始されます。
  - `overallGraceSec`（既定 `0.0`、推奨上限 `DEFAULT_OVERALL_GRACE_SEC = 120.0`）に正の秒数を渡すと、`overallTimeoutSec`（既定 300 秒）到達時点で新規マイク送信を止めつつ、進行中の Muse の返答再生が終わるまで（最大 `overallGraceSec` まで）待ってから終了します。アプリ側で WakeLock を取得する場合は `overallTimeoutSec + overallGraceSec + マージン` に合わせてください。
- **効果音・アバター・ウェイクワード**: `AvatarSync.sync` で静止画と状態別 MP4 を同期し、`AndroidSoundPlayer`（および残響ガード `PlaybackEchoGuard` / `isPlayingOrInEchoTail`、遅れて届いた録音を録音時刻で判定する `PlaybackEchoGuard.overlaps`）と `soundPlayCommand(player)` で `sound.play`（最大 512 KiB / 30 秒）を提供します。`WakeWordDetector` は `feed16k`・`feed24k`・`feed48k` および `feedPcm(pcmLe, sampleRateHz)` で 16/24/48 kHz のモノラル PCM を二重リサンプリングなしで受け取り、`setSuppressed(Boolean)`（および `listenForCalls(isSuppressed = ...)`）で自端末の再生音・チャイム中の自己発火防止と再生後の状態クリアを公式 ESP32 と同様に行えるほか、`setThreshold`・`resetWindow`（ノイズ推定を維持したまま判定窓・抑止期間・ピークのみクリア）・`resetWithThreshold`・`threshold`・`takePeakWindowMean` で感度調整・診断を行えます。使用後は必ず `close()` を呼んでください。
