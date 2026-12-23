# MuseDive for Android

[English](README.md)

Muse に話しかけると、Muse が Android の電話を操作します。MuseDive は電話を自分の Muse にガジェット
（「MuseDive Android」）として登録し、Muse の `phone.*` の指示をユーザー補助（アクセシビリティ）サービスで
実行します。画面の文字を読み、タップ・スワイプ・入力（日本語や絵文字も）・アプリを開くことができます。

**[GitHub Releases から APK をダウンロード](https://github.com/notef-neighbor/musedive-android/releases)** ・ [設計](docs/DESIGN.md) ・ [対応コマンド](docs/API-REFERENCE.md)

自分の Muse を使う非公式のコミュニティプロジェクトです。ESP32 基板は不要です。同じスマホの Muse との初回ペアリングには、信頼できる Mac と USB ケーブルを使います。開発中のため、重要な操作を頼むときは画面を確認してください。

**プライバシー**　操作のため、画面の文字や画像、音声入力が Meta のサーバー上の自分の Muse に送られることがあります。最後に送った画面画像は次の画像で置き換わるまで Muse に残ります。機密情報を扱うアプリは「くわしく」で除外し、操作を止めるには通知から一時停止するか、Android の設定でユーザー補助をオフにしてください。ペアリングファイルや SDK トークンは共有しないでください。

## ビルド

通常は Releases の署名済み APK を使ってください。ソースからアバター付きでビルドするには Android NDK 27.2.12479018 が必要です。[描画モジュール](avatar/README.md)を参照してください。開発版と公開版は署名が異なるため、切り替えには再インストールと再ペアリングが必要です。

必要なもの: JDK 17 以上（`JAVA_HOME` を設定するか `PATH` に `java`）、Android SDK の platform android-36
（`local.properties` に `sdk.dir=…`、または `ANDROID_HOME`）。

```sh
./gradlew test assembleDebug
```

できる APK は `app/build/outputs/apk/debug/app-debug.apk` です。Gradle は wrapper が決まった版を取ってきます。
ライブラリの版は `gradle/libs.versions.toml` で固定しています。

## 入れ方

Releases から APK をダウンロードし、SHA-256 が公開値と一致することを確認してからスマホで開きます。以下のデバッグ版の手順は開発者向けです。

Android 8.0（API 26）以上。Muse に画面の画像を渡すのは Android 11 から、キーボードに頼らない入力は Android 13 からです。

- USB でつなぎ、開発者向けオプションをオンにして: `adb install -r app/build/outputs/apk/debug/app-debug.apk`
- または APK を電話にコピーして開きます（ファイルアプリに「不明なアプリのインストール」を許可）。

Android 13 以降では、Google Play 以外から入れたアプリはそのままではユーザー補助をオンにできません。
設定 › アプリ › MuseDive › ⋮ › **制限付き設定を許可** を先に押してください。セットアップのその段でも案内します。

## セットアップ（アプリの中）

1. **ようこそ**
2. **MuseDive が読むもの、その理由**: 読んで **同意する** を押します（これより前には何もオンにしません）。
3. **ユーザー補助**: 設定 › ユーザー補助 で MuseDive をオンにします。
4. **マイク** と 5. **通知**: どちらも許可します。
6. **裏でも動き続けるようにする**: MuseDive を「最適化しない」／「制限なし」にします。
7. **Muse とペアリング**（次の節）
8. **MUSE の使い方**　タップで会話、長押しで非表示。左右の端までドラッグすると顔だけが残ります。顔をタップすると元に戻ります。クイック設定の「MUSE」タイルかアプリのホーム画面で、接続を保ったまま表示を切り替えられます。
9. **開始**: つながりを始め、そのまま保ちます。通知に状態と **話す**・**一時停止**・**終了**（Muse の操作中は
   **止める** も）が出ます。

話すボタンを押して話すと、Muse が電話を操作します。今の画面はそのままです。終わると「Muse」と最後の答え、
答えが無いときは「できたよ ✓」が出ます。**くわしく** では、セットアップの各項目、ペアリング、最近の指示
（名前・結果・かかった時間だけで、画面の文字は残しません）、MuseDive が決して読んだり触ったりしないアプリの
一覧を見られます。

**文字で頼む**　アプリのホーム画面にある「Muse に文字で頼む」に用事を書いて「送る」を押します。マイクは要りません。声で頼んだときと同じように Muse がアプリを操作し、返事を読み上げて画面にも出します。送れなかった文章は入力欄に戻ります。

**別のチャットから頼む**　Muse の別のチャットからも、この専用チャットへ文字で用事を渡せます（`chat.send_text`）。たとえば Muse アプリで「MuseDive Android の `chat.send_text` で『メモを開いて、牛乳と書いて』と送って」と頼みます。スマホ側の Muse がアプリを操作し、返事を読み上げ、結果を元のチャットに返します。話すボタン・一時停止・止めるで、いつでも中断できます。

音声での新しい会話は、MuseDive 専用のサイドチャットにまとめます。アプリの再起動や再接続後も同じチャットを使います。アプリのデータを消去したり再インストールしたりすると、新しいチャットになります。過去のメインチャットの履歴は移動しません。

## Muse とペアリング

**このスマホの Muse とつなぐ**

1. 初回だけ、Bluetooth が使える自分の Mac に USB でつなぎます。Android の開発者向けオプションで USB デバッグをオンにし、この Mac を許可します。周囲の端末が先に接続しないよう、人の少ない場所で行ってください。
2. Mac に Xcode Command Line Tools と Android SDK Platform Tools を用意し、[中継スクリプト](mac-relay/start.command)を開きます。求められたらスマホのシリアル番号を入力し、Bluetooth を許可します。
3. Android の MuseDive で「このスマホの Muse とつなぐ」を開き、[SDK トークン](https://gadgets.muse.ai/settings/sdk-tokens)をコピーし、「貼り付けて開始」を押します。
4. 案内が出たら同じスマホで Muse を開き、Devices で Allow community devices をオンにして MG-mac を追加します。Wi-Fi を聞かれたら Use current connection を選びます。
5. MuseDive に戻って登録先を確認します。中継が終了したら USB を抜き、今回オンにした USB デバッグをオフにします。必要に応じて接続を開始します。以降は Mac は不要です。

**ペアリングファイル（今使えます）。** ペアリング用のスクリプトは MuseDive for iPhone のリポジトリ
[github.com/notef-neighbor/musedive-iphone](https://github.com/notef-neighbor/musedive-iphone) にあります。
Bluetooth のある Mac と `swiftc`（Xcode か Xcode Command Line Tools: `xcode-select --install`）が必要です。
そのリポジトリを clone して:

```sh
git clone https://github.com/notef-neighbor/musedive-iphone.git && cd musedive-iphone
bash Scripts/muse-pair.sh --token-file /path/to/sdk-token --out ~/muse-pairing-android.json
```

スクリプトの案内に合わせて Muse アプリでガジェットを追加し、できたファイルを電話にコピーして（例:
`adb push ~/muse-pairing-android.json /sdcard/Download/`）、**Muse とペアリング › ペアリングファイルを選ぶ**
で選びます。MuseDive は Muse に確かめてから Android Keystore で暗号化して保存し、コピーを消すか聞きます。
この電話用に新しいファイルを作ってください。iPhone のファイルを使い回すと、2 台が Muse の登録を取り合います。
ファイルには Muse のトークンが入っているので、コミットや共有はしないでください。

**Bluetooth（作ってあるが未検証）。** Muse アプリが別の電話やタブレットで動いているときに使います。
Muse の SDK トークンを貼り付けて **Bluetooth ペアリングを開始** を押し、別の端末の Muse アプリでガジェットを追加します。

## テスト

```sh
./gradlew test                       # 通信・指示・プラン・知らせを JVM で
ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest   # エミュレーター（android-35）で
```

端末上のテストは自分でユーザー補助をオンにし、デバッグ版だけにあるテスト画面を操作します: 文字と位置の読み取り、
パスワード欄、タップ、日本語と絵文字の入力、Enter、スワイプ、キー、スクリーンショット、プラン、アプリを開く、
ホーム。ユーザー補助の設定を変えるので、自分の電話ではなくエミュレーターで動かしてください。

## 構成

[docs/STRUCTURE.md](docs/STRUCTURE.md) を見てください。

## ライセンス

Apache License 2.0（[LICENSE](LICENSE)）。一部は Meta の Muse Gadget SDK を翻訳したものです。
[NOTICE](NOTICE) と [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) を参照。
