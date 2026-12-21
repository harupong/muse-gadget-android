# muse-gadget-android

Wi-Fi 経由で Muse VM へ接続する Android 向け Kotlin ライブラリです。[Meta Muse Gadget SDK](https://github.com/meta/muse-gadget-sdk) のプロトコルを実装しています。Android 11（API 30）以上を対象とし、UI や端末の操作は利用アプリで実装します。

| AAR | 機能 | 依存関係 |
|---|---|---|
| `core` | BLE Pairing v5、Device API、Noise XX、Link、コマンド、チャット、TTS、クラッシュ報告 | ネイティブ依存なし |
| `media-rtc` | リアルタイム音声、H.264 映像受信、Opus 双方向通話、アバター同期、`sound.play` | 同じ版の `core` を自動取得 |
| `wakeword` | Hey Muse 推論、24 kHz から 16 kHz への変換、プリロール | 単独で利用可能 |

`media-rtc` と `wakeword` は `armeabi-v7a` と `arm64-v8a` の JNI を同梱します。利用アプリでの JNI 再ビルドは不要です。

## 導入

**初回発行前です。** 以下は [JitPack のマルチモジュール配布](https://docs.jitpack.io/building/#multi-module-projects) を利用する場合の例です。`v0.1.0` は公開予定版の例で、発行後は実際のタグを指定してください。ローカル検証は[発行前の確認](docs/muse-protocol-scope.md#発行前の確認)を参照してください。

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
// アプリの build.gradle.kts
dependencies {
    val version = "v0.1.0"
    implementation("com.github.nuitsjp.muse-gadget-android:media-rtc:$version")
    implementation("com.github.nuitsjp.muse-gadget-android:wakeword:$version")
}
```

テキスト対話だけなら `com.github.nuitsjp.muse-gadget-android:core:$version` を指定します。

## ペアリングと保存

- アプリ専用のバックアップ対象外ディレクトリを `GadgetStateStore` に渡します。例は `GadgetStateStore(File(context.noBackupFilesDir, "muse"))` です。保存内容は平文なので、利用者間で共有したりログに出力したりしないでください。保存先ごとに同じインスタンスを使います。
- `AndroidBlePairingServer` には Bluetooth が有効で BLE Peripheral として機能する端末が必要です。Android 12 以降では `BLUETOOTH_CONNECT` と `BLUETOOTH_ADVERTISE` をアプリから実行時に要求します。ペアリングごとにインスタンスを作成して `start()` を呼びます。受付中は Bluetooth の表示名を一時的に変更します。終了時は `stop()` を呼びます。
- SDK トークンを使う場合は `store.saveSdkToken(...)` をペアリング開始前に実行します。トークンは `confirm_app` の確認後の暗号化ステータスに含めます。
- `wifi: "optional"` を通知します。SSID とパスワードが空または省略された場合はトークンのみ保存します。新しいネットワークへの接続が必要な場合は `WifiSetup` を渡し、指定の認証方式を守って接続できた場合だけ `true` を返します。アプリ側で必要な権限と利用者の同意を取得してください。
- 単回使用トークンの更新には `store.refresh(pairing)`、VM 起動には `store.wake(pairing, vmId)` を使います。更新後はペアリング情報を読み直します。別プロセスや複製した保存先から同じトークンを同時に更新しないでください。

## Link での対話例

ペアリング済みの端末からサイドチャットに1件送信する例です。アプリが用意した空でないスレッド ID を `thread` に渡します。接続を維持するアプリでは `run` の終了結果（`LinkOutcome`）に応じて再接続や再認証を管理してください。

```kotlin
import jp.nuits.muse.audio.AndroidSoundPlayer
import jp.nuits.muse.audio.soundPlayCommand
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
            guide = "Use desk.read to read a label. Use sound.play for short MP3 clips.",
            capabilities = JSONObject().put("audio", true),
        )
        val read = Command("desk.read", "Read a label",
            required = mapOf("key" to Parameter(JsonType.STRING, "Label key")),
        ) { args ->
            JSONObject().put("label", args.getString("key"))
        }
        AndroidSoundPlayer().use { player ->
            val link = LinkSession(
                noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
                vmId = MuseApi.vmSessionId(vm),
                vmAuthToken = vm.vmAuthToken,
                device = device,
                ownerGuard = { store.pairingMatchesOwner(owner) },
                commands = { listOf(read, soundPlayCommand(player)) },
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
    }
```

- `Command` のハンドラーは成功時のペイロードを返します。例外・タイムアウト時は SDK が `ok: false` と `error` を返します。キャンセル可能な処理を使い、ブロッキング処理は適切なディスパッチャーで実行してください。
- 名前はドット区切りの小文字英数字と下線で、各部分は英字から始めます。全体で64文字以内です。`system.`、`file.`、`device.`、`link.` は予約されています。`device.guide` は SDK が登録します。
- 実行制限は1〜600,000 ms、既定30,000 ms です。登録時のみ5,000 ms を加えます。登録全体が256 KiB を超える定義は実行対象からも外し、`onCommandsOmitted` で通知します。応答全体が96 KiB を超えた場合はエラーを返します。引数は必須・任意の型を確認し、宣言した項目だけを渡します。
- `chat` は購読を開いてから送信します。サイドチャットでは履歴のセッション、端末、送信確認 ID と `root_message_execution_id` を照合します。送信だけなら `sendChat`、履歴の照合は `chatHistory` を使います。音声返信は `voice = true` を指定し、返信の `messageId` を `streamTts` に渡して MP3 断片を受け取ります。
- 障害報告は任意です。常駐サービスの実行全体を `store.crashReports.trackService { ... }` で囲み、同じ `crashReports` を Link に渡します。処理から漏れた例外の回数を記録し、次の登録成功後に送ります。例外の本文やスタックは送りません。OS による強制終了は検出しません。

## 音声・映像・ウェイクワード

`RealtimeVoiceCall` と `RealtimeVideoCall` の `run` は `VoicePcmSource` と `VoicePcmSink` を受け取ります。既定の実装は `AndroidMic24kCapture` と `AndroidPcm24kTrack` です。音声は 24 kHz、モノラル、PCM16LE です。録音前にアプリで `RECORD_AUDIO` を取得し、終了したら両方を閉じます。映像は `VideoH264Sink` を実装するか、`AndroidH264SurfaceDecoder.attachSurface` を使い、終了時に `release()` を呼びます。

`AvatarSync.sync` はアプリ専用の保存先に静止画と状態別 MP4 を同期します。`soundPlayCommand` は同じ VM の MP3（最大512 KiB）を取得し、30秒まで再生します。成功は再生開始を示します。`WakeWordDetector` には 24 kHz のモノラル音声を `ShortArray` で渡し、終了時に `close()` を呼びます。

## ビルドと検証

JDK 17、Android SDK 35、Build Tools 36.0.0 を使用します。`./gradlew test lint assembleRelease` で検証し、各モジュールの `build/outputs/aar/` に AAR を出力します。Windows では `.\gradlew.bat` を使用します。
上流追随、Python 相互運用テスト、JNI の再生成は[検証手順](docs/muse-protocol-scope.md)にまとめています。

本体は [MIT](LICENSE) です。第三者のコード、モデル、テストベクターは [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照してください。
