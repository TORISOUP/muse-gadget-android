# Muse Gadget SDK プロトコル仕様要約

この文書は、Meta が公開している [meta/muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)（Apache-2.0）の Wi-Fi 直接接続ガジェット向け仕様（`protocols/` および `linux/src/musegadget/`）を要約したものです。このライブラリが検証済みとしている公式 SDK コミットは `upstream/muse-gadget-sdk.json` の `baselineCommit` で管理しています。追随範囲と検証手順は [../muse-protocol-scope.md](../muse-protocol-scope.md) を参照してください。

---

## 1. 全体フロー

1. **BLE セットアップ（Link setup）**: スマホの Muse アプリと BLE ペアリング（Pairing v5）を行い、デバイストークンを受け取る。
2. **VM 検索**: `GET /fetch_vms` でアカウントの Muse VM 一覧と VM ごとの Bearer トークンを取得し、接続先 VM を選ぶ。
3. **制御リンク確立**: `wss://<noise_host>/v1/noise?vm_id=<vm_id>` に接続して Noise XX ハンドシェイクを行い、`link.register` で端末情報とコマンド（`commands_v2`）を登録する。
4. **コマンド実行**: Muse からの `link.invoke` に対し `link.result` を返す。
5. **音声・映像通話**: 音声は `/voice/realtime`（NDJSON + Base64 PCM 24 kHz）、映像は `/voice/calls/media-endpoint` + `/voice/calls/join` + ICE-lite / SRTP（Opus 48 kHz + H.264）で通信し、終了時は必ず `POST /voice/end-call` を送る。

---

## 2. BLE セットアップ（Pairing v5）

- **GATT UUID**: サービス `7fdd3d1c-38ea-46cf-8b46-314ecf5f240c`、RX `4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01`、TX `d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c`。
- **アドバタイズ配置**: 主パケット（`advData`）に Flags・セットアップ用サービス UUID・製造者データ `0xFFFF <flags>`（Wi-Fi ガジェット未設定時は `0x00`）を入れ、スキャン応答（`scanResp`）に `MuseGadgetXXXXXX` のデバイス名を入れる。
- **チャンク分割**: 先頭 3 バイト `0xFE, index, total`、1 パケット最大 `min(MTU - 3, 160)` バイト、最大 255 チャンク / 8192 バイト、通知間隔 50 ms。暗号化前の平文エラー 4 種は分割せず送る。
- **暗号化**: P-256 ECDH + HKDF-SHA256（`hatch-link ble setup v1`）+ AES-256-GCM。`pairing_client_finished` 確認後に `pairing_confirmed`（`sdk_token` があれば同梱）を返し、続けて暗号化された `wifi_scan` / `provision_v2` を処理する。
- **`wifi_failed` 理由コード**: `not_found`、`wrong_password`、`unsupported_security`、`no_ip`、`timeout`、`muse_unreachable`（不明時は省略）。
- **許可ホスト**: API は `https://api.muse.ai` または `https://hatch-api.meta.ai`、Noise ホストは `hatch.metaaivm.com` のみ許可し、それ以外は `error_invalid_host` で拒否する。

---

## 3. トークン更新・Muse API・TLS

- **トークン更新**: アクセス寿命約 4 時間に対し 3 時間経過で `POST /device_token/refresh`（`Authorization: Bearer hatch_refresh:<refresh_token>`）を実行する。サーバーは 1 世代前のリフレッシュトークンまでしか受理しないため、到達した可能性がある未応答ローテーション後は 300 秒待機し、中断記録（`.rotation.json`）を残す。HTTP 401 で失効した場合はペアリングを拒否マーク付きで削除する。
- **リダイレクト**: 同一オリジン（scheme / host / port 一致）のみ最大 5 回追跡し、POST は 307 / 308 のみ追跡する。
- **TLS ルート証明書検査**: OS の信頼ストアで検証したチェーンに対し、秘密鍵漏洩が起きた 2 ルート（`emSign ECC Root CA - G3`、`Comodo AAA Services root`）は証明書・公開鍵（SPKI）SHA-256 の両方で接続を拒否する。計画引退した 2 ルート（`emSign Root CA - C1`、`emSign ECC Root CA - C3`）は接続を許可したまま警告ログを 1 回出力する。

---

## 4. 制御リンク・コマンド・障害報告

- **WebSocket / Noise**: パターンは `Noise_XX_25519_AESGCM_SHA256`、受信 WebSocket フレーム上限は 128 KiB（超過時は `1009` で切断）。ハンドシェイク完了後のテキストフレームは無視する。
- **サービス多重化**: `GADGET`（6）で `POST /api/gadget/control` ストリームを維持し、`DAEMON`（0）でチャット・TTS・通話等の HTTP / ストリーム要求を送る。制御ストリームの 1 メッセージ送信上限は 256 KiB、コマンド応答上限は 96 KiB。
- **登録とコマンド**: `device_family` は `"gadget"`、`model_id` は `[a-z0-9-]{1,64}`、`model_name` は `"` と `\` を除く印字可能 ASCII 1〜128 文字。コマンド実行枠は同時 4 件で、`device.guide` と `device.skills` は枠外で即時応答する。`link.register` の応答より先に `link.invoke` が届いた場合も実行する。
- **結果コード**: Skills 規則の標準エラーコードは `unknown_skill`、`invalid_params`、`busy`、`unsupported`、`failed`、`timeout`。
- **エラー報告（`link.error_report`）**: 任意機能。`schema_version: 1`、`kind: "crash"`、`reason`（`unhandled_exception` / `unclean_exit`）、`consecutive_count`、`version`（印字可能 ASCII 1〜31 文字）、`uptime_seconds`、`fault.cause`（印字可能 ASCII 1〜47 文字）のみを登録完了後に 1 回送信し、全体 512 バイト未満に収める。例外メッセージ本文・パス・URL・個人情報は一切含めない。

---

## 5. 音声通話・映像通話・ウェイクワード

- **音声通話**: 通話専用セッション（`registerDevice = false`, `appId = "hatch-web"`）上で `POST /voice/realtime?call_id=<uuid>` を開く。`hatch.voice.session` 受信で準備完了とし、要求した `thread_id` と異なる場合は拒否する。送信音声は 24 kHz モノラル PCM16LE（1 フレーム最大 960 サンプル＝40 ms）。半二重では再生終了後 `出力遅延 + 200 ms + 入力遅延`（各遅延は最大 2000 ms）までマイク入力をゲートする。
- **映像通話**: `GET /voice/calls/media-endpoint` と `POST /voice/calls/join`（Thrift Compact + SRTP `AES_CM_128_HMAC_SHA1_80`）の後、通知された IP と DNS 解決アドレスに対して UDP / TCP（RFC 4571）で ICE-lite 接続を張り、Opus（PT 111, 48 kHz, 20 ms, 32 kbps）と H.264（PT 127）を送受信する。
- **通話終了**: どの終了理由でも `POST /voice/end-call` を送り、HTTP 2xx かつ `ok == true` かつ `result.ok == true` の二重確認をもって受理完了とする。
- **ウェイクワード**: 24 kHz 入力を 16 kHz に変換して既定の日英対応モデル（`hey_muse_ja_en.pte`、`hey_muse.pte` と入出力・状態契約互換）で推論し、検出時は直前 1 秒のプリロール音声を通話冒頭で最大 3 倍速キャッチアップ送信する。プリロール後に 5 秒間発話がなければ `no_speech` で終了する。
