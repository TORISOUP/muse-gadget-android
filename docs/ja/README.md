# muse-gadget-android

[English](../../README.md)

Wi-Fi 経由で Muse VM へ直接接続する Android ガジェット向けの Kotlin ライブラリです。[Meta Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) のプロトコルを公式 Linux 参照クライアントに合わせて実装しています。画面表示や端末制御は利用アプリ側で実装します。

最低対応バージョンは `v0.3.0` から **Android 9（API 28）** です（`v0.1.0` と `v0.2.0` は Android 11 / API 30 以上）。

| モジュール（AAR） | 機能 | 依存関係 |
|---|---|---|
| `core` | BLE Pairing v5、Device API、Noise XX、制御リンク、コマンド・`device.skills`、チャット、TTS、クラッシュ報告 | ネイティブ依存なし |
| `media-rtc` | リアルタイム音声、H.264 映像受信、Opus 双方向通話、16/24/48 kHz 音声入出力、アバター同期、`sound.play` | 同じ版の `core` を自動取得 |
| `wakeword` | 「Hey Muse」推論、16/24/48 kHz 入力、プリロール保持 | 単独で利用可能 |

`media-rtc`（`libmuse_opus.so`：Xiph libopus 1.5.2）と `wakeword`（`libmuse_wakeword.so`：Meta Hey Muse モデル）は `armeabi-v7a` と `arm64-v8a` のビルド済み JNI を同梱しています。利用アプリ側での JNI ビルドは不要です。

## 導入

[最新の正式 Release](https://github.com/nuitsjp/muse-gadget-android/releases/latest) のタグを確認し、[JitPack](https://jitpack.io/#nuitsjp/muse-gadget-android) から使用する全モジュールを同じバージョンで取得してください。

```kotlin
// settings.gradle.kts の dependencyResolutionManagement 内
repositories {
    google()
    mavenCentral()
    maven("https://jitpack.io") {
        content { includeGroup("com.github.nuitsjp.muse-gadget-android") }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    val version = "v0.4.0" // 最新の正式 Release タグを指定してください
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$version")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$version")
}
```

テキスト対話とコマンドだけなら `com.github.nuitsjp.muse-gadget-android:core:$version` のみで利用できます。

## ドキュメント一覧

| 文書 | 内容 |
|---|---|
| [guide.md](guide.md) | 開発ガイド：ペアリング・保存、`LinkSession`、コマンド、`GadgetService`、チャット、音声・映像通話、ウェイクワード |
| [protocol-spec.md](protocol-spec.md) | Meta 公式 Muse Gadget SDK のプロトコル仕様要約 |
| [../migration.md](../migration.md) | `v0.1.0` 以降の API 移行手順と通話コード例 |
| [../muse-protocol-scope.md](../muse-protocol-scope.md) | 公式 SDK の追随範囲、Python 相互運用テスト、JNI 再生成手順 |
| [../../THIRD_PARTY_NOTICES.md](../../THIRD_PARTY_NOTICES.md) | 第三者ライセンスと帰属表示 |

## ビルドと検証

JDK 17、Android SDK 35、Build Tools 36.0.0 を使用します。`./gradlew test lint assembleRelease`（Windows では `.\gradlew.bat`）で単体テスト・Lint・Release AAR 生成を実行できます。本体ライセンスは [MIT](../../LICENSE) です。
