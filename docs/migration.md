# v0.1.0 からの移行

このブランチの API と既定値を記載する。取得するタグは[最新の正式 Release](https://github.com/nuitsjp/muse-gadget-android/releases/latest)で確認し、使用する全モジュールを同じ版にそろえる。

## Hey Muse の感度調整

従来の `WakeSensitivity` 3段階は引き続き使える。個別の閾値を指定する場合は
`WakeWordDetector.resetWithThreshold(0.13f)` で推論状態・判定履歴をまとめて消去するか、`setThreshold(0.13f)` で `microfrontend` の環境ノイズ推定とストリーミング状態を保ったまま閾値だけを更新する（テスト計測の開始前など、通常待機へ戻さない範囲でノイズ推定を保ったまま5回平均窓と検知後の抑止期間・ピーク値だけを消すには `resetWindow(threshold)` を使う。感度調整から通常待機へ戻す境界や連続再試行では、直前の発話による再発火を防ぐため `resetWithThreshold(threshold)` で推論状態を含めて初期化する。現在値は `threshold` で取得できる）。また、`sound.play` やチャイム等の自端末再生音による自己発火・ノイズ推定汚染を防ぐには `setSuppressed(true / false)`（`listenForCalls` では `isSuppressed = { echoGuard.isActive(soundPlayer) }`）を使う。値は 0 より大きく 1 未満で、低いほど誤検知が増える可能性がある。以降の `reset()` でも指定値を維持する。

`takePeakWindowMean()` は前回の読み取りまたはリセット以降、検知判定の対象になった直近5回の推論スコアの平均の最大値を返す。検知直後の抑止期間と5回に満たない区間は集計せず、対象がなければ 0 を返す。単発の最大値を返す `takePeakScore()` とは別々に読み取れる。検知の成否には `feed16k()`・`feed24k()`・`feed48k()` または `feedPcm(pcmLe, sampleRateHz)` の戻り値を使う。`AndroidMic24kCapture.nextCapturedFrame()` の `nativePcm` と `nativeSampleRate` を `feedPcm` に渡すと、16 kHz / 48 kHz マイクでも 24 kHz を経由しない 1 段の信号経路で推論できる。

## サイドチャットで通話する

`vmId` には接続対象の VM、`threadId` にはアプリが選択したサイドチャットの ID を渡す。メインなら `null` とする。空文字や空白だけの値は拒否される。通話の `callId` や準備応答の `sessionId` をチャットの ID として使わない。

```kotlin
import jp.nuits.muse.audio.AndroidMic24kCapture
import jp.nuits.muse.audio.AndroidPcm24kTrack
import jp.nuits.muse.protocol.GadgetStateStore
import jp.nuits.muse.protocol.RealtimeVoiceCall
import jp.nuits.muse.protocol.withCallSession

// アプリで録音の許可を取得してから呼ぶ。
suspend fun talk(store: GadgetStateStore, vmId: String, threadId: String?): String =
    store.withCallSession(vmId) { link ->
        AndroidMic24kCapture().use { mic ->
            AndroidPcm24kTrack().use { speaker ->
                val call = RealtimeVoiceCall(
                    session = link,
                    deviceId = link.device.nodeId,
                    threadId = threadId,
                    screen = true,
                )
                call.run(mic, speaker)
            }
        }
    }
```

- `withCallSession` は現在のペアリングを読み直し、VM が1件だけ一致した場合に通話用の接続を開く。通常のデバイス登録は行わない。通話用の `appId` は既定で `hatch-web`。指定する数値は正の符号付き64ビット整数の10進表記とする。
- 音声は指定先と準備応答の `thread_id` が一致してから `VoiceCallEvent.Ready` を通知する。未指定なら相手が割り当てた `thread_id` を `call.threadId` と終了本文に反映する。指定先が異なる場合は失敗し、別チャットへ発信しない。
- 映像は `RealtimeVideoCall(session = link, deviceId = link.device.nodeId, videoSink = decoder, threadId = threadId)` を使う。JOIN の内部、HTTP の本文、終了要求に同じ指定を使う。表示には `AndroidH264SurfaceDecoder`、Annex B 保存には `VideoStream`、同時出力には `VideoOutputs` を使う。保存完了と `error`、`dropped` を確認し、デコーダーやファイルはアプリで解放する。

## 入力と既定値

| 項目 | 移行時に確認すること |
|---|---|
| 画面と無音終了 | 音声の `screen` は既定で false。画面付き端末は true を明示する。アプリ独自の短いカウントダウンには `silenceTimer` を渡す。 |
| 期限 | 無音45秒、全体300秒、全体上限到達時の返答完了猶予0秒（`overallGraceSec`、推奨上限 `DEFAULT_OVERALL_GRACE_SEC = 120.0`）、準備35秒、終了10秒。映像通話はメディア未着10秒。引数名は順に `idleTimeoutSec`、`overallTimeoutSec`、`overallGraceSec`、`readyTimeoutSec`、`cleanupTimeoutSec`、`mediaTimeoutSec`。`overallGraceSec > 0` の場合、全体上限到達時点で新規マイク送信を止め、進行中の Muse の返答再生完了のみを最大 `overallGraceSec` まで待ってから終了する。 |
| PCM 入出力 | 24 kHz モノラル PCM16LE。`AndroidMic24kCapture` は初回フレーム読み取り時にマイクを開き、既定（`deviceRate = null`）ではその初回読み取り時に API 29+ の `nativeInputRate(audioSource)` と `captureRateFor(...)` で端末マイクのネイティブレート（`16000`・`24000`・`48000`）を自動検出し、`16000` Hz 時は広帯域 `Pcm16To24` 窓付き sinc 変換、`48000` Hz 時は `Pcm48To24Downsampler` 変換を行う（固定レート指定も可。自動検出時の `deviceRate` プロパティは初回読み取り前まで `null`）。`audioSource`（既定 `VOICE_RECOGNITION`）、1次ハイパスフィルタ `highPassHz`（既定 `80.0` Hz、`0.0` で無効）、ノイズフロア上限付きの自動プリアンプ補正 `autoGain`（既定 `true`、最大 `+15.0` dB、実効ゲインは `appliedGainDb`、発話判定補正用の自動倍率は `autoGainScale`）、手動ソフトウェアゲイン `gainDb`（既定 `0.0` dB、`-24.0..30.0` dB、開始前後とも変更可、単体処理は `MicPcmConditioner`）に対応し、`nextCapturedFrame(produce24k = true)` でリサンプル前の `nativePcm` と通話用の `pcm24k` を取得できる（待機中のウェイクワード監視などで `produce24k = false` を渡すと、全サンプルレートで 24 kHz 変換を省略して空の `pcm24k` を返し、`true` に戻した時点でリサンプラー状態を初期化して再開する）。各フレームの `captureEndElapsedMs` は録音が終わった時刻（`SystemClock.elapsedRealtime` 基準）で、読み取り後の処理が遅れても変わらない。録音時刻を取得できない端末で、録音バッファにたまっていた音声は `null` になる。`earliestStartElapsedMs` は録音が始まった可能性のある最も早い時刻で、終了時刻が不明な間も直前のフレームから連続するとみなして返す。`AndroidPcm24kTrack` は `usage` で `AudioAttributes.USAGE_*`（既定 `USAGE_ASSISTANT`）を選べる。入出力遅延は既定（`null`）で `AudioTimestamp` から自動実測し、固定値で上書きする場合のみ `inputLatencyMs` / `outputLatencyMs`（最大 2000 ms）を渡す。 |
| ペアリング状態 | `GadgetStateStore.pairingState()` で `GONE` / `VALID` / `INVALID` / `UNCLEAR` / `REJECTED` を区別できる。Muse 側で削除・失効されたペアリングは `reject()` により `rejected.json` へ記録され、再起動後も再接続しない。`GadgetService` は、接続中にトークンが更新されていても同じペアリングなら失効させ、別のペアリングへ切り替わっていれば残す。`LinkSession` の `onUnpaired` で解除通知直後に処理できる。 |
| マイク | 既定は半二重。ヘッドホン等で全二重を使う場合は `halfDuplex = false`。 `micThreshold` は 0〜32767、0 で無効。閾値を設定した場合、送信した発話の収録時点から400ミリ秒は小声も通す。保留などで送信前に破棄した発話はこの期間を延ばさない。音声の `collectMicStats = true` で `micStats`（`sentSamples`・`mutedSamples`・`belowThresholdFrames`・ゲート破棄分 `gatedSamples` / `gatedSeconds`）を参照できる。 |
| WAV 入力 | `WavAudio` は `data` の長さが `0xffffffff` または `0x7fffffff` の場合、入力の終端まで読み取る。このとき最後のサンプルが1バイトしかない場合や、長さが確定している入力で必要なサンプルが不足する場合、`nextFrame()` が `IllegalArgumentException` を送出する。通話中の読み取りエラーも扱う。 |
| イベント | `ResponseStarted`、`ResponseDone`、`AudioChunk` を扱う。 `PlaybackFlushed.responseIds` は破棄した応答を表す。 `AudioChunk.offset` はサンプル単位。コールバックで録音・再生を待たない。 |

起動語の待機を使う場合は `WakeWordDetector` の `listenForCalls` を明示的に実行する。感度は `WakeSensitivity`、モデルは `model` で指定し、使用前に `selfCheck()`、終了時に `close()` を呼ぶ。指定モデルのエラーはそのまま呼び出し元に返る。

起動語で通話を開始すると、誤検出でも通話が終わるまでマイク入力が送られる。待機を無効にしたときに発信準備と通話も中止できるよう、`onWake` から同じコルーチンで通話を実行し、`listenForCalls` のジョブをキャンセルして終了を待つ。

`onWake` の中で VM と所有者を再確認する。入力には `WakeWordInput.nextFrame()`・`backlogBytes()`・`autoGainScale` を渡し（`listenForCalls` には `autoGainScale = { mic.autoGainScale }` を渡す）、`wakePreRollBytes` に `preRollBytes` を指定する。起動語を除いた場合も値は 0 とする。音声通話ではプリロール後の送信音声に5秒発話がなければ `no_speech` で終了する。自動ゲイン適用前の換算で300 RMS以上の音は、種類を問わず発話とみなす。自動ゲインで増幅している間は、それより小さい音も40ミリ秒の窓で分析し、声の高さを持つ音が音色を変えながら80ミリ秒以上続けば発話とみなす。300 RMS未満では、段階的に大きくなる広帯域の雑音や、一定の電子音・休止を挟む断続音を発話に数えない。音程が連続または高速に変わる音は声と区別できず、終了を取り消す場合がある。判定は入力フレームの長さに依存しない。プリロール内の音は80ミリ秒に数えない。手動発信は `wakePreRollBytes = null`。ライブの開始待ちバッファが上限を超えた場合は `WakeWordBacklogException` となる。検出器の再待機前に通話の終了を確認する。

## 終了と接続の扱い

- 音声通話と映像通話の共通操作は `RealtimeCall` で扱える。`RealtimeVideoCall.bargeIn()` は音声通話と同じ suspend 関数になった。従来の同期呼び出しは通話に紐づくコルーチン内へ移す。映像固有の `requestKeyframe()` は引き続き `RealtimeVideoCall` で呼び出す。
- 通話インスタンスは1回限り。利用者が終了を選んだら `requestHangup()` を呼ぶ。`run` の戻り値は終了理由。準備失敗や終了未確認は例外になる。外側からキャンセルされたらキャンセルを伝播させる。
- `admissionSent` は開始要求の送信を試みたことを表す。準備通知を受け取れなかった場合も新しい通話を自動で発信しない。`endCallAcknowledged` と音声の `mediaDrainIncomplete` は別に確認する。処理中の例外に加えて終了も失敗した場合は、元の例外が送出され、`cleanupError` に終了失敗が残る。
- `onRemoteCleanupFailed` で受け取った終了本文を再送する場合は、同じ所有者と同じ VM にだけ、元のバイト列を変更せずに送る。`LinkSession.sendEndCall(body, timeoutMs)` の戻り値が `EndCallResult.ACKNOWLEDGED` のときだけ終了が確認できたと判断する。`REJECTED` は HTTP 4xx、`UNCONFIRMED` はそれ以外の確認できない応答を示す。通信失敗やキャンセルは例外として伝わる。本文や認証情報はログに残さない。
- 登録接続を複数回張るアプリでは `GadgetService` を使うか、`CommandSlots` を接続間で共有する。`device.health` は組み込み。ガイドを出さない場合は `guide = null` として `capabilities` も省略する。障害報告は任意。
- `streamHttp` では応答順序と上限を検査する。ストリームの HTTP 拒否は `HttpStatusException` の状態コードと制限付き本文を確認する。送信したチャットの成否を区別するには `sendAndWait` を使い、`ChatResult.problem` と `partial` を確認する。

## 再設定と効果音

- BLE の再設定に限り `start(force = true)` を使う。既定は現在の接続での確認。Wi-Fi 設定をアプリに委ねるときは `mode = ProvisioningMode.CONFIGURE_WIFI` と `wifiSetup` を同時に渡す。`TOKENS_ONLY` は接続確認を行わないため `SavedPairing.vmVerifiedAtSetup` が false になる。
- 独自の `SoundPlayer` は `interruptions: Long` を持ち、通話開始・消音・停止で増やす。`play(mp3, limitMs, beforeStart)` の準備完了後、再生直前に `beforeStart()` を呼ぶ。消音時は `State.MUTED` を返す。`AndroidSoundPlayer.isPlayingOrInEchoTail()` および `PlaybackEchoGuard` で再生中＋終了後の残響時間（既定 220 ms）を一貫して判定できる。録音は遅れて届くため、マイク音声を除外するかどうかは `PlaybackEchoGuard.overlaps(player, captureStartElapsedMs)` に録音開始時刻として `CapturedPcmFrame.earliestStartElapsedMs` を渡して判定する。録音時刻が不明なフレームも、再生中に録音された可能性があれば除外できる。MP3 の上限は 512 KiB、ダウンロードは45秒、再生は30秒。取得が終わるまでの中断でも古い音を再生しない。

## Voice silence limits

`CallSilenceTimer { seconds -> ... }` keeps the 7/15/30 second defaults. Use `CallSilenceTimer(CallSilenceConfig(3000, 5000, 10000)) { seconds -> ... }` for initial, normal and question waits in milliseconds, and pass `isBusy = { ... }` (`CallSilenceTimer(isBusy = ...) { ... }` or `CallSilenceTimer(config, isBusy) { ... }`) to pause the silence countdown while auxiliary device audio such as `sound.play` is playing. All limits must be positive. The silence timer counts only after Muse's reply audio has finished draining from the playback queue and device buffer (`VoicePlayback.replying`).

## Skills と Wi-Fi 失敗理由コード

- `device.skills` は組み込みコマンドとして登録済みコマンド一覧（`{"v":1,"skills":[...]}`）を即時返却する。未登録コマンドへのエラーコードは `CommandCodes.UNKNOWN_SKILL`（`"unknown_skill"`）、ハンドラー自身のキャンセルは `CommandCodes.FAILED`（`"failed"`）となる。`CommandFailure.code` は `[a-z][a-z0-9_]{0,31}` のみ受け付ける。
- `ProvisioningMode.CONFIGURE_WIFI` で `WifiSetup.failureReason()` を実装すると、`WifiFailure` の理由コード（`not_found`、`wrong_password`、`unsupported_security`、`no_ip`、`timeout`、`muse_unreachable`）を `wifi_failed` に含めて通知できる。

## 音声ターン制御と返答ポーズ中の半二重保持

- `RealtimeVoiceCall(..., turnListener = VoiceTurnListener)` を渡すと、有効な発話が受理された時点で `onInputCommitted(VoiceTurn)`、対象ターンの処理と可聴音声の再生が完了した時点で `onPlaybackCompleted(VoiceTurn)` を受け取れる。送信 ID が明示された別の入力への応答が完了しても、現在のターンの完了として誤通知しない。`stopInput()` は通話接続と音声出力を維持したまま以降の音声入力取得・送信を停止し、停止後にサーバーから新しく始まった発話イベントやターン通知も遮断する（録音デバイスの解放は呼び出し側で行う）。
- `RealtimeVoiceCall(..., userSpeechListener = UserSpeechListener)` を渡すと、利用者の発話の開始と終了、逐次の文字起こし（`onTranscriptDelta`）、確定した全文（`onTranscriptDone`、認識できなければ空文字）を受け取れる。通話先を確認して `VoiceCallEvent.Ready` を通知した後から有効になる。指定しなければ従来と同じ動作になる。
  - 字幕はサーバーの `itemId` ごとに管理する。次の発話や Muse の返答が始まった後や `stopInput()` 後にも、停止前に開始された発話の全文が届くことがある。確定した字幕に後から差分を追加することはない。
  - 返答再生中への割り込み発話では、既存の再生破棄（`VoiceCallEvent.PlaybackFlushed`）の後に `onSpeechStarted` が通知される。`onSpeechStopped` は開始通知済みの `itemId` に対してのみ通知される。
  - `onSpeechSuppressed(itemId)` を受け取ったら、その ID の字幕だけを確定済みでも取り消す。抑制された発話の続きや全文は通知しない。
  - コールバックは通話の受信処理中に同期的に呼び出される。重い処理は別に実行する。コールバックから例外が伝わると通話が終了する。
- `RealtimeVoiceCall(..., holdMicDuringReplyTurn = true)` を指定すると、返答開始から終了まで文間の短い無音ポーズ中も半二重マイクゲートと `speaking` 状態を保持する（終了通知欠落時は 3 秒静穏で自動解除し、全二重や `bargeIn()` 割り込みは維持する）。
