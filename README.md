# muse-gadget-android

Meta の [muse-gadget-sdk](https://github.com/meta/muse-gadget-sdk)（Wi-Fi / Cloud 直結型 Muse Link プロトコル一式）を Kotlin / Android 向けに移植・パッケージングするクライアントライブラリです。

公開アプリである [echo-muse](https://github.com/nuitsjp/echo-muse) やそのフォーク利用者が、プロトコル追随やネイティブビルドを個別に保守することなく、UI や独自コマンドのカスタマイズに専念できるようにすることを目的としています。

全体のリポジトリ構成・背景・移行手順および `synoa` との関係については、管理リポジトリ（`nuitsjp/muse-gadget-sdk-management`）の `README.md` もあわせて参照してください。

---

## 1. 配布方針と公開タイミング

- **配布経路**：[JitPack](https://jitpack.io/)（利用者が GitHub PAT 等の認証設定なしで `./gradlew` ビルドできるようにするため、GitHub Packages Maven ではなく JitPack を採用）
- **想定 Maven 座標**：`com.github.nuitsjp.muse-gadget-android:<module>:<tag>`（単一 AAR とする場合は `com.github.nuitsjp:muse-gadget-android:<tag>`）
- **公開設定の切り替え**：リポジトリ作成時点では **Private** です。初回実装・検証・`THIRD_PARTY_NOTICES.md` の整備が完了し、`echo-muse` から JitPack 経由で参照する段階で **Public** に変更します。
- **ライセンス**：本体コードは [MIT License](LICENSE)。同梱するネイティブバイナリ（ExecuTorch / ESP-NN / TFLite Microfrontend / libopus 等）および公式テストベクターの著作権表示・ライセンス条件は `THIRD_PARTY_NOTICES.md` に明記します。

---

## 2. モジュール構成と移植対象の範囲

上流 `meta/muse-gadget-sdk` のうち、Wi-Fi で直接 Muse VM に接続するガジェットに必要な全機能を以下の 3 モジュール構成（予定）で提供します。現在の `echo-muse` にある実装をベースに抽出し、未実装だったテキストチャット応答抽出・TTS・コマンド契約検証・64bit ABI 対応を追加します。

### `:core`（通信・認証・制御・テキスト対話）

| 機能領域 | 上流の主な対応パス | 初期移植ベースと実装要件 |
| --- | --- | --- |
| BLE Pairing v5・フレーミング | `linux/src/musegadget/ble_framing.py`, `pairing.py`, `pair.py`, `ble_setup.py`, `ble_server.py`, `protocols/README.md` | `echo-muse` の `BlePairing.kt` / `AndroidBleGattServer.kt` を汎用化。`confirm_app`、3 バイト分割フレーミング、`sdk_token` 送信、`wifi: "optional"` / Wi-Fi 設定コールバックに対応。 |
| デバイス認証・VM API・TLS | `linux/src/musegadget/muse_api.py`, `server_hosts.py`, `tls.py`, `identity.py`, `config.py` | `echo-muse` の `MuseApiAndLink.kt` / `MuseTrustManager.kt` / `RequestGates.kt` / `GadgetStateStore.kt`。侵害済み Root CA 拒否、同一オリジンリダイレクト制限、`hatch_refresh:` 二重付与防止、単回使用 `refresh_token` 保護、`vm/wake` ジッター付きバックオフを維持。 |
| Noise XX 多重ストリーム | `linux/src/musegadget/noise/*` | `echo-muse` の `NoiseStack.kt`（`Noise_XX_25519_AESGCM_SHA256`、65,489 バイトチャンク分割、Protobuf エンベロープ）。 |
| Link 制御・デバイス記述・障害報告 | `linux/src/musegadget/link_client.py`, `streaming.py`, `service.py`, `device_guide.py`, `error_report.py`, `protocols/DEVICE.md`, `protocols/ERROR_REPORT.md` | `/api/gadget/control` セッション、`device.guide`（構造化 `capabilities` 対応）、次回登録時のクラッシュ報告（`error_report`）を実装。 |
| カスタムコマンド・ディスパッチャ | `linux/src/musegadget/executor.py`, `commands.py`（OS 固有部を除く） | 下記「3. コマンドディスパッチャ仕様」の 5 項目を実装し、アプリ側が `suspend (JSONObject) -> JSONObject` ハンドラーを型安全に登録できるようにする。 |
| テキストチャット・TTS ストリーム | `linux/src/musegadget/muse_turn.py`, `link_client.py` (`send_chat`, `stream_tts`), `protocols/test-vectors/reply-text-v1.json` | **新規追加**（`synoa/internal/muse/chat/` に Go 版の先行実装あり）。`root_message_execution_id` による最終応答抽出（commentary 除外・delta 完了待機）と返信音声ストリーム取得を実装。 |

### `:media-rtc`（リアルタイム音声・映像通話・アバター）

| 機能領域 | 上流の主な対応パス | 初期移植ベースと実装要件 |
| --- | --- | --- |
| リアルタイム音声通話 | `linux/src/musegadget/voice_call.py`, `voice_audio.py`, `voice_gate.py`, `linux/tests/vectors/realtime_voice.json` | `echo-muse` の `RealtimeVoiceCall.kt` / `SpeechActivity.kt` / `CallSilenceTimer.kt`（24kHz PCM16LE、割り込み後の返信音声フェンシング、admission レコード設定）。 |
| アバター同期・VM 音声再生 | `esp32/components/muse/muse_avatar*`, `esp32/main/sound_play.c` | `echo-muse` の `AvatarSync.kt`（`/api/gadget/identity` 静止画・状態別 MP4 取得）に加え、ESP32 側で先行追加された `sound.play`（VM 上の MP3 再生）にも対応。 |
| RTC 映像・Opus 双方向通話 | `linux/src/musegadget/video_call.py`, `voice_video.py`, `rtc/*`, `protocols/VIDEO.md` | `echo-muse` の `RtcVideoCall.kt` / `RtcCryptoAndStun.kt` / `RtpH264.kt` / `MuseOpus.kt` および `libmuse_opus.so`（Thrift Compact JOIN、STUN、RFC 3711 SRTP/SRTCP、RTP H.264 再構成）。Surface 描画や `AudioRecord`/`AudioTrack` 入出力はインターフェース化し、既定の Android 実装を同梱する。 |

### `:wakeword`（ウェイクワード検知）

| 機能領域 | 上流の主な対応パス | 初期移植ベースと実装要件 |
| --- | --- | --- |
| Hey Muse 推論エンジン JNI | `esp32/components/muse_wakeword/**/*`, `linux/wakeword/**/*`, `linux/src/musegadget/wakeword*.py` | `echo-muse` の `MuseWakeWord.kt` / `native/wakeword/muse_wakeword_jni.c` / `scripts/build_wakeword.py`。ExecuTorch + ESP-NN + TFLite Microfrontend による推論と 24kHz→16kHz リサンプラー。 |

- **ネイティブ ABI 対応要件**：`:media-rtc`（`libmuse_opus.so`）と `:wakeword`（`libmuse_wakeword.so`）は、Echo Show 5 第 2 世代向けの **`armeabi-v7a`** に加え、一般的な Android 端末・タブレットでも NDK なしでそのまま利用できるよう **`arm64-v8a`**（必要に応じてエミュレータ用 `x86_64` も）をビルドして AAR に含めます。

---

## 3. コマンドディスパッチャ仕様（`executor.py` / `commands.py` からの抽出範囲）

Linux の子プロセス起動や Android 固有の端末操作は SDK に含めず、以下の **5 つのプロトコル契約** のみをディスパッチャとして実装します。

1. **コマンド名と定義の検証**：名前形式 `[a-z][a-z0-9_]*(\.[a-z][a-z0-9_]*)+`（最大 64 文字）、予約プレフィックス（`system.` / `file.` / `device.` / `link.`）の衝突拒否、`timeout_ms`（1〜600,000ms、既定 30,000ms）の範囲検査。
2. **猶予時間の自動付与**：`link.register` の `commands_v2` へ登録する際、ハンドラーの実行制限より **+5,000ms（`TIMEOUT_GRACE_MS`）長い `timeout_ms`** を Muse に申告し、タイムアウト応答が返る前に Muse 側が待機切れになるのを防ぐ。
3. **登録メッセージのサイズ予算管理**：`link.register` 全体のエンコード長が制御ストリーム上限（256 KiB）を超えないか実測し、超過するコマンドを登録・実行対象から安全に除外する。
4. **呼び出し引数の型検証とフィルタリング**：`link.invoke` 受信時に `required` / `optional` の JSON 型（`string`, `integer`, `number`, `boolean`, `object`, `array`）を検証し、未宣言キーを除去してハンドラーに渡す。
5. **実行タイムアウトと出力上限保護**：宣言された `timeout_ms` でコルーチンを打ち切り、応答ペイロードが制御ストリーム上限を超えないよう（非 ASCII 文字の JSON エスケープ膨張を考慮して 96 KiB 目安で）切り詰めまたはエラー化し、失敗時は `{"ok": false, "error": "..."}` に統一する。

---

## 4. 移植対象外（明確に除外するもの）

- **ホスト任意シェル・ファイル操作**：`executor.py` の `system.run`・`_run_child`・`Account`・`reaper.py`、`fileops.py`（`file.read` / `file.write`）、`commands.load()`（`/etc/musegadget/commands.d` 読込）、`/proc` 依存の `device_health()`。Android アプリの単一 UID サンドボックスではシステム操作の役に立たず、認証情報露出リスクになるため含めません。
- **端末固有のアプリ機能**：音量変更、画面輝度、MediaSession 操作、権限要求画面の遷移、時計 UI、焼き付き防止モーションなどは `echo-muse`（または各利用者のアプリ側）が上記のコマンドディスパッチャに登録して実装します。
- **MCU 専用 BLE プロトコル**：`protocols/mgcommands.h`、`xplat/`、`zephyr/`、`beken/`（Wi-Fi 非搭載マイコン向けのスマートフォン中継 BLE プロトコル）。
- **Linux 単体 CLI / TUI**：`cli.py`、`terminal_chat*.py`、`doctor.py`。

---

## 5. 上流追随・検証基盤と安全境界

このリポジトリでも `echo-muse` から以下の管理構成を引き継ぎます。

- **`upstream/muse-gadget-sdk.json`**：このライブラリで検証完了した上流コミット SHA（`baselineCommit`）と、上流全ファイルの分類規則（`scopeRules`）を記録します。`"repo"` には `https://github.com/meta/muse-gadget-sdk.git` を設定します。また、上流 `esp32/` で先行実装される Link コマンドやチャット仕様（`esp32/components/muse/muse_chat_*`, `esp32/main/sound_play.*` 等）も `review_test` で検知できるようにします。
- **`tools/interop/check_upstream.py` / `verify_interop.py`**：`uv` 環境で公式 Python 実装および公式テストベクター（`link_pairing_v5.json`, `vm-select-v1.json`, `reply-text-v1.json`, `realtime_voice.json`, `distrusted_roots.pem`）と Kotlin 実装を突き合わせるクロス言語検証を行います。`MUSE_SDK_DIR` 環境変数で管理リポジトリの `muse-gadget-sdk` サブモジュールを直接参照できます。
- **厳守する安全境界**：
  1. 上流リポジトリ内のシェルスクリプト（`install.sh` / `build.sh` 等）は実行しない。
  2. 実機の認証情報（`pairing.json`, `muse-credentials`, `sdk_token`, `owner.key`）を参照・変更・コミットしない（テストには合成データのみを使用する）。
