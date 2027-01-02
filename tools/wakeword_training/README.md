# 日英ウェイクワードの学習と評価

このディレクトリで学習条件、入力のライセンス、エクスポートと評価の手順を管理する。
生成物は作業ツリー外に保存する。スモーク用のモデルを Android SDK にコピーしない。

## Linux での検証

Linux ファイルシステム上で Python 3.12、uv 0.14.0、GCC、G++ を使う。
あらかじめ `tools/interop/check_upstream.py` 等で公式 SDK を `.cache/muse-gadget-sdk` に取得しておく（または `MUSE_SDK_DIR` で指定する）。
リポジトリのルートで次を実行する。出力先に `smoke/` または `full/` があると上書きせずに停止するため、再実行時は新しい出力先を指定する。検証済みのファイルは `data/` とダウンロード済みのアーカイブを再利用できる。

```bash
set -euo pipefail
T="$PWD/tools/wakeword_training"
SDK="${MUSE_SDK_DIR:-$PWD/.cache/muse-gadget-sdk}"
W="$(mktemp -d "$HOME/ww-XXXXXXXX")"
export UV_PROJECT_ENVIRONMENT="$W/env"
export OMP_NUM_THREADS=4 OPENBLAS_NUM_THREADS=1
uv sync --project "$T" --frozen --extra cpu
"$W/env/bin/python" -u "$T/run.py" --smoke --device cpu --work "$W" \
  --ww "$SDK/esp32/components/muse_wakeword"
(cd "$T" && WW_WORK="$W" "$W/env/bin/python" -m unittest -v test_training)
```

`--device auto` は CUDA が使えるときに GPU を選ぶ。`--device cuda` は GPU がなければ停止する。
`--cache <dir>` を指定すると、本番時の `step2_v2.pkl`・`extra_v2.pkl`・`ambient_train.npy`・`ambient_cal.npy` を再利用・保存できる（`cache_meta.json` に入力マニフェスト・特徴量生成コードのハッシュを記録し、不一致時は停止する）。
本番用には `--smoke` を外す。本番評価を通過した成果物を SDK へ反映するときは、`full/hey_muse_ja_en.pte` と `full/hey_muse_ja_en.json` を `native/wakeword/models/` へ、`full/ATTRIBUTION.md` を `licenses/wakeword/ATTRIBUTION.md` へコピーし、`scripts/build_wakeword.py` で両 ABI の `libmuse_wakeword.so` を再生成する。GPU 版の依存関係は `--extra gpu` を使う。
コンテナの場合は本ディレクトリで `docker build --build-arg MODE=cpu -t ww-training .`、
続いて `docker run --rm -v "$W:/work" ww-training --smoke --device cpu` を実行する。
Dockerfile は公式 SDK の対象コミットから必要なコンポーネントだけを展開する。公式シェルスクリプトは実行しない。

## 1. 取得と利用条件

`datasets_manifest.json` で取得 URL、リビジョン、ファイル単位の SHA-256、用途、帰属を指定する。
更新時は各配布元の説明とライセンスを読み、許可条件と照合してからハッシュを更新する。
`step1_fetch_and_audit.py` は固定したカードのハッシュとライセンス表記を先に検査し、音声ファイルのハッシュが異なると停止する。
追加の配布元はコードの許可リストにも明示する。Mei は pyopenjtalk-plus に同梱された音声とライセンスを照合する。
ライセンス文書の自動検査の対象は登録した表記と内容の変更。個別契約の解釈や権利の確認は人が行う。

- Kokoro の話者を学習、スコア調整、評価に分ける。補間は学習話者同士だけに限定する。
- Piper の LibriTTS は学習用 ID 0〜399、調整用 ID 400〜407、評価用 ID 880〜903 に分ける。その他の Piper 音声は学習用。Open JTalk の Mei は評価専用。
- Tiny Voca Japanese v4 の日本語 2 話者 F2・M2 は学習専用。Apache-2.0 のカードを確認し、固定した ONNX と音素表だけでローカル合成する。
- 東北大学の HTS voice tohoku-f01 は学習専用。1 名の 4 種類の話し方（平常・怒り・喜び・悲しみ）を使う。配布元の同じコミットから取得した `COPYRIGHT.txt` の CC BY 4.0 表記と、各ファイルの SHA-256 を確認する。
- FLEURS の日英 dev と train は、言語とファイルごとに先頭から 10 件ごとに 1 録音を調整用に確保し、残りを学習に使う。dev は短い合成音声の背景や通常発話の負例として使い、train は追加学習と調整で長い発話を扱う。スモークでは dev の学習区間を 8 件ごとに 1 件使う。
- LibriSpeech の train-clean-100 と AMI の遠隔マイク train は、ファイルごとに学習用と調整用に分ける。FLEURS の test、LibriSpeech の test・validation と AMI の遠隔マイク test は評価専用。音声時間はデコードしたサンプル数で求める。
- 本番の環境音には MUSAN の `noise/free-sound/` を使う。配布元の `LICENSE` にある Public Domain 表記と `ANNOTATIONS` の背景音一覧を検査し、34 件のうち 21 件を学習、13 件を連続評価に使う。ほかのディレクトリは取得しない。
- 放送と音楽の評価には、[米国政府のラジオ演説](https://commons.wikimedia.org/w/index.php?title=File:George_W._Bush%27s_weekly_address_\(August_15,_2008\).oga&oldid=1271374778) と [Kimiko Ishizaka 氏のピアノ録音](https://commons.wikimedia.org/w/index.php?title=File:Kimiko_Ishizaka_-_Bach_-_Well-Tempered_Clavier,_Book_1_-_01_Prelude_No._1_in_C_major,_BWV_846.ogg&oldid=642970982) を使う。Wikimedia Commons の指定版で米国政府著作物と CC0 の表記をそれぞれ確認し、録音は評価に限る。
- クラウド音声 API は使わない。ツール、元音声、合成音声、認証情報を生成モデルに同梱しない。

## 2. 合成と特徴量

`synthesis.py` に発話と音素、`step2_synthesize_and_features.py` に話速・ピッチ・音量・室内反射・雑音条件を記述する。
本番は通常、小音量、背景会話 SNR 10/5/0 dB、ハム、雑音、残響、残響と会話の 9 条件。
本番の学習では MUSAN の環境音を負例にも混合用の雑音にも使う。背景会話には読み上げ音声も含む。
24/48 kHz から FIR で 16 kHz に変換し、公式 `ww_frontend.c` を通す。FIR は Android SDK の `52b34b19` に合わせた 191/381 タップ、遮断周波数 7.68 kHz。学習側は音量調整後に整数化するため、丸め境界で SDK と 1 だけ異なる場合がある。
`c_ext/build.py` で ESP-NN、microfrontend、ExecuTorch のアーカイブを検証し、ホスト用ライブラリをビルドする。

## 3. 学習とエクスポート

損失関数 `wake_loss()`（[step3_train_and_export.py](step3_train_and_export.py)）は、発話終端前後の don't-care マージン、局所 5 ステップ窓平均での正例捕捉、5 ステップ窓・フレーム双方の負例抑制、正例と類似語ペアのマージン損失、および極端なロジット膨張を抑える正則化（`|z| > 6`）を組み合わせる。

本番では、次の処理を順番に実行する。

1. `additional_speech.py` で学習用話者だけを使い、日英の声質を混ぜた日本語と、話者・話速・音響条件をそろえた正例と類似語の組を作る。例えば「ヘイ ミューズ」と「へい、ニュース」で、呼びかけの間や母音をそろえて発音の違いを学習させる。Piper の話者 128〜255 を使い、英語の音素で日本語訛りの語尾を近似した音声と英語の正例・類似語を合成する。Tiny Voca Japanese では長母音、語尾の母音、途中の間を変え、同じ声・話速・背景で対になる 13,824 件を作る。tohoku-f01 では話速と高さを変えた日本語の組を 6,912 件作る。Piper の話者 256〜399 では英語の呼びかけと類似語を 10,368 件作る。対にした音声の 6 条件（`clean`・`standby`・`noise`・`speech5`・`standby_room`・`room_speech`）には、2 秒間の環境音を先に入力して 80 Hz HPF を通す待機条件と、広帯域雑音・SNR 5 dB の背景会話を含める。
2. `refinement.py` の `train_and_mine()` で MixedNet を直接学習する。1 ステップ（286 クリップ）を、基本発話（76）・日英混合日本語（20）・追加発話 4 群（Piper 日本語訛り 14・Tiny Voca 18・tohoku-f01 20・Piper 英語 12 の計 64）・連続通常発話負例（96、うち 45% は 5 周ごとに再選する高得点上位 1/8）・5 群均等の正例／類似語ペア（15 組＝30）で構成し、発話側には時間伸縮・区分線形 VTLP（`alpha ∈ [0.88, 1.12]`）・周波数マスク・微弱ノイズを加える。基本学習 45 周のあと、連続通常発話の 3 開始位置（0・10・20 ms）全体から高得点の 5 ステップ窓に先行する 225 フレーム履歴を抽出するハード負例マイニングを 2 ラウンド（1,024 件で 10 周、1,536 件で 10 周）実行し、各段階の末尾エポック（6・4・4 周）の重みを平均したうえで `BatchNorm2d` 統計量を 200 バッチで再計算する（SWA）。
3. 調整用の音声だけで、5 回平均が 0.22 を超えるかどうかを調べ、最終層のバイアスを 0.125 刻みで調整する。調整用の連続通常発話（約 10.8 時間）を 0・10・20 ミリ秒ずらした 3 通りで計測し、各開始位置の誤起動が 1 時間あたり 0.46 回以下、3 通りの平均が 0.36 回以下、短窓（2.25 秒）の誤受理が 1 時間相当で 0.4 件以下（連続ストリームがない場合は 0.1 件以下）、類似語の誤受理が日本語 5.0% 以下・英語 5.5% 以下となる最大バイアスを選ぶ。3 通りは同じ録音のため評価時間には加算しない。最終評価は別の音声を量子化後のモデルに連続入力して行う。

スモークでは `fit()` による短期学習と `calibrate()` による簡易調整のみを実行する。
初期乱数 seed は 29。追加の合成・学習・量子化用の抽出では処理ごとに 101、291〜297、299、301、303、364、368、377 を固定している。機器や演算ライブラリが異なる場合の重みのバイト一致は保証しない。

`export_model.py` は通常推論とストリーミング推論を比較する。PyTorch PT2E の重み観測下限を float32 の epsilon にし、
入出力を int8 に固定する。ExecuTorch の Python 変換処理は `c_ext/build.py` の固定コミットから読み、wheel の flatc を使う。
CPU 演算が残る、デリゲートが複数になる、状態の量子化係数が変わる、日英入力で C と参照実装の確率が 1 回でも違う場合は停止する。

## 4. 評価と引き渡し

`step4_evaluate_and_attribution.py` は上流と生成モデルに同じ音声を入力する。
短い発話は毎回リセットし、長時間負例はファイル単位で状態を連続させる。長時間負例は読み上げ、会議、環境音、英語のラジオ放送、ピアノ演奏。放送と音楽は各 1 件で、日常の視聴環境を網羅しない。
判定は `ww_detector.c` を使う。5 回の平均が閾値を超えたときに発火し、2 秒間抑制する。
スモークの負例ストリームは動作確認用の合成雑音 30 秒。この結果から実使用時の誤起動率は判断できない。本番では評価専用音声 20 時間未満で停止する。

| ファイル | 用途 |
| --- | --- |
| `run.json` | seed、実行デバイス、入力定義の SHA-256、分割ごとの件数と追加学習の内訳 |
| `calibration.json` | 調整用話者と通常発話の判定結果、開始位置ごとの時間・誤起動数、バイアス補正量 |
| `evaluation.json` | 新旧の閾値別・言語別・エンジン別の検出率、類似語の誤受理率、音源別の誤起動数、1 時間当たりの誤起動数。既定 0.22 では音響条件別・話者別にも検出件数と母数を記録する |
| `hey_muse_ja_en.pte` と同名の JSON | 推論用モデル、SHA-256、入出力と 6 状態の仕様・合計バイト数、参照実装と一致した推論回数 |
| `ATTRIBUTION.md` | 使用した音声、ライセンスと帰属 |

推奨閾値は既存プリセットに対し、日本語の検出率が向上し、英語の検出率、日英それぞれの類似語誤受理率、時間当たりの誤起動率が悪化しない点から選ぶ。
該当点がなければ null。スモークでは推奨値を出さない。SDK 組み込みの前に、既定 0.22 での日本語改善と英語・誤起動の比較を人が判断する。
本番の合格品だけを SDK に反映し、両 ABI の再ビルドと検証、Echo Show 5 での本人確認に進む。公開は別途明示依頼が必要。

### 試作モデルの長時間評価を再現する

上記のスモーク実行後、同じシェルで次を実行すると、本番用のファイルを取得して長時間負例だけを再測定できる。
再学習は行わず、スモークの `evaluation.json` を残したまま、別の JSON に音源別の結果を記録する。

```bash
PYTHONPATH="$T" "$W/env/bin/python" - "$W" "${MUSE_SDK_DIR:-$PWD/.cache/muse-gadget-sdk}/esp32/components/muse_wakeword" <<'PY'
import sys
from pathlib import Path
from native import Native
from step1_fetch_and_audit import fetch
from step4_evaluate_and_attribution import measure, write_json

work, ww = map(Path, sys.argv[1:])
files = fetch(work, False)
native = Native(work)
for model in (ww / "models/hey_muse.pte", work / "smoke/hey_muse_ja_en.pte"):
    report = measure(native, model, [], files, False)
    write_json(work / (model.stem + "-by-source.json"), report)
PY
```

## GCP 実行

`python gcp/run_gcp_job.py --project PROJECT_ID --mode gpu --output OUTPUT_DIR` はローカルに送信予定のファイルと起動スクリプトを作る。
`--check` は gcloud で課金設定・割り当て・イメージを読み取る。GPU は対象リージョンの通常の L4 と全リージョン合計の両方に 1 基以上の空きが必要。
起動前にコンソールで有料請求先、適用対象、残高と期限を確認する。GPU に使えるか不明なクレジットは合算しない。
対象プロジェクトだけに、クレジットを差し引く前の費用を通知する予算を設定する。Compute Engine では予算通知に遅延があり、金額による自動停止はできない。
見積もりと構成を提示し、起動を明示許可された場合だけ `--approved` を付ける。
VM、Cloud Storage、専用サービスアカウントの作成・削除権限と、VM へのサービスアカウント割り当て権限が必要。

- 実行時には直前に確認した適用可能な円残高（端数切り捨て）を `--available-credit-jpy`、そのうち最も早い失効日を `--credit-expiry YYYY-MM-DD` に指定する。残高が今回の見積もりに余裕を持たせた 1,500 円未満、または最長稼働後の日本日付までに失効する場合は起動しない。料金変更時には再見積もりする。残高の自動取得や請求額の保証は行わない。
- 事前検査を通過した時点で `OUTPUT_DIR/launch.json` を排他的に作成し、同じ出力先での重複起動を防ぐ。応答が途絶えた場合も自動再試行しない。実行名をもとにクラウド側の作成・稼働状況を確認する。
- us-central1-a、GPU は g2-standard-8（L4 1 基、最大 10 時間）、CPU は e2-standard-8（最大 18 時間）。ディスクは pd-balanced 100 GiB。
- バケットを非公開にし、専用アカウントにそのバケット内のオブジェクト権限だけを付与する。送信するファイルは `package()` が列挙する。GitHub 認証情報を含めない。
- OS の停止予約、実行タイムアウト、GCE の最大実行時間を設定する。正常終了・異常終了ともに終了状態、ログ、生成済みの結果、SHA-256 を回収対象にする。最大実行時間に達した場合は GCE で VM と起動ディスクを削除するため、転送が完了していない成果物は失われ得る。
- ローカルのコマンドは回収まで動かし続ける。結果は実行名ごとのディレクトリに展開し、ハッシュを照合する。終了処理で VM、ディスク、専用アカウント、バケットを削除し、同名の VM・ディスク・バケットの残存を確認する。
- ローカルの強制終了や通信断では回収や削除に失敗し得る。停止後もディスクやバケットには費用が生じ得る。表示された実行名を使い、残存リソースと回収の有無を確認する。
