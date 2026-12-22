# MuseDive セットアップ中継 for Linux (Ubuntu)

同じ Android スマホ上の MuseDive と Muse をペアリングするための中継プログラムです。
[`../mac-relay/`](../mac-relay/) の Linux 版で、役割と通信手順は Mac 版とまったく同じです。
Mac が手元にない場合に、Ubuntu（ライブ USB でも可）で初回登録だけを行うためにあります。
登録が済めば、この中継もパソコンも不要になります。

中継はただの橋渡しで、暗号処理はせず、SDK トークンを見ることもありません。
暗号化されたペアリングはスマホ側がすべて行い、中継はバイト列を運ぶだけです。

> **状態**: `mac-relay/Relay.swift` の動作仕様をもとに実装しましたが、**実機での動作確認はまだ取れていません**。
> うまくいかない場合は Mac 版（`../mac-relay/`）が確実です。

## Ubuntu ライブ USB での一括セットアップ

ライブ環境は再起動すると全部消えるので、起動のたびに次を上から貼って実行してください。

```sh
# 1. 必要なパッケージを入れる（universe リポジトリが無効なら先に有効化）
sudo add-apt-repository -y universe 2>/dev/null || true
sudo apt update && sudo apt install -y adb python3-dbus python3-gi bluetooth git

# 2. Bluetooth サービスを起動し、アダプタの電源を入れる
sudo systemctl start bluetooth
bluetoothctl power on

# 3. このリポジトリ（フォーク）の linux-relay ブランチを取得して中継フォルダへ
#    （main ブランチには linux-relay フォルダがありません）
git clone -b linux-relay https://github.com/karuta88/musedive-android.git
cd musedive-android/linux-relay

# 4. スマホを USB でつなぎ、スマホ側で USB デバッグを許可してから実行
chmod +x start.sh
./start.sh
```

`ANDROID_SERIAL` 環境変数が未設定なら、実行時にシリアル番号を聞かれます
（Android の「設定 → デバイス情報 → シリアル番号」）。
`start.sh` は依存パッケージや Bluetooth サービスの不足を検出すると、
入れるための `apt` コマンドを表示して止まります。

## 必要なもの

- Bluetooth Low Energy（4.0 以降）対応アダプタのある Ubuntu。BlueZ（`bluetooth` パッケージ）の bluetoothd が動いていること
- `adb`（Ubuntu の `adb` パッケージ、または Android SDK Platform Tools。旧名の `android-tools-adb` は 22.04 以降にはありません）
- Python 3 と `python3-dbus`、`python3-gi`
- 信頼できる場所と USB ケーブル。**コミュニティ版のペアリング手順は最初に接続してきた Bluetooth クライアントを信頼する**ので、人の少ない場所で行ってください

## 手順（Mac 版と同じ流れ）

1. スマホを USB でつなぎ、開発者向けオプションで USB デバッグを有効にして、このパソコンを許可します。
2. `./start.sh` を実行します（シリアル番号は環境変数 `ANDROID_SERIAL` でも渡せます）。
3. Android で MuseDive →「Muse とペアリング」→「このスマホの Muse とつなぐ」を開き、
   [Muse Gadgets](https://gadgets.muse.ai/settings/sdk-tokens) で SDK トークンをコピーして「貼り付けて開始」を押します。
   トークンをこのパソコン側に入力することはありません。
4. 広告（アドバタイズ）が始まったら、同じスマホの Muse を開き、「デバイス」でコミュニティデバイスを有効にして **MG-mac** を追加します。
   Wi-Fi を聞かれたら「現在の接続を使う」を選びます。MuseDive に戻って登録先の VM 名を確認してください。
   自分が始めた接続でない場合はすぐ中止してください。
5. 中継が終了するまで待ち、USB を抜いて、今回のために有効にした USB デバッグをオフに戻します。
   接続が始まっていなければ MuseDive から開始してください。新しいペアリングが既存のペアリングを上書きすることはありません。

中継の待ち時間は最大 5 分です。Android 側はセットアップ画面を前面に最大 150 秒保ち、ソケットの読み取りタイムアウトは 3 分です。
キャンセルや切断のあとは、両側ともやり直してください。

## 2 台目のスマホ（家族など）

スマホ 1 台ごとに、上の手順 1〜5 をもう一度行います。中継は 1 回に 1 台です。

- 前のスマホで中継が終了してから USB を差し替え、`./start.sh` をもう一度実行して、そのスマホのシリアル番号を入力します。
  同じ起動中のライブ USB なら、パッケージのインストールはやり直さなくてかまいません。
- SDK トークンと Muse は**そのスマホを使う人のもの**を使います。本人が自分のアカウントで Muse Gadgets を開いてトークンをコピーし、
  本人のスマホに貼り付けて、本人のスマホの Muse で MG-mac を追加します。
  他人のトークンを使うと、そのスマホはトークンの持ち主の Muse に登録され、画面や音声もそちらの Muse に送られます。
- ペアリングはスマホごとに新しく作られます。別のスマホのペアリングを使い回すと、2 台が Muse の登録を取り合います。

## エミュレータでの probe

デバッグ APK とテスト APK を入れた emulator-5556 に対して、Bluetooth を使わずに中継の疎通だけを確認できます
（Mac 版の `--probe` と同じで、偽のトークンで端末情報だけを要求します）。

instrument は中継接続まで前景でブロックするので、probe は**別ターミナル**で実行してください。

```sh
# ターミナル1
adb -s emulator-5556 shell am instrument -w -e class gg.neighbor.musedive.MacRelayTest#hostDiscovery -e macRelay true gg.neighbor.musedive.test/androidx.test.runner.AndroidJUnitRunner

# ターミナル2
ANDROID_SERIAL=emulator-5556 ./start.sh --probe
```

成功すると `Relay discovery passed.` と表示されます。

## アダプタの確認（btmgmt info は不要）

中継は起動するとすぐ、スマホを待つ前に Bluetooth アダプタを確認します。
`btmgmt info` の「supported settings」に `advertising` があるかどうかと同じ情報を、BlueZ の `Adapter1.Roles`（`peripheral` があるか）から読んでいます。
対応していなければ、その理由を表示して止まります。手動で確かめたい場合は、Ubuntu のターミナルで `bluetooth` サービスを起動したあとに次を実行してください。

```sh
sudo btmgmt info    # supported settings に le と advertising があれば使えます
```

## Mac 版（CoreBluetooth）との違い

BlueZ の D-Bus API に合わせたため、Mac 版と完全には同じにならない点があります。

- **通知のフロー制御**: CoreBluetooth は「次を送ってよい」タイミングを教えてくれますが、BlueZ には相当する合図がありません。そのため通知キューは短いタイマ（10 ミリ秒間隔）で小出しにします。
- **購読した端末の特定**: TX 特性に `NotifyAcquired` を持たせているので、bluetoothd は購読時に StartNotify ではなく `AcquireNotify` を呼び、購読した端末のパスと MTU を渡してきます。最初に購読（または書き込み）した端末を所有者とし、ほかの端末の購読は `org.bluez.Error.Failed` で断ります（このエラーなら bluetoothd は StartNotify に切り替えません）。所有者が購読をやめたり切断したりすると bluetoothd が通知用ソケットを閉じるので、Mac 版の didUnsubscribeFrom と同じく端末ごとに検知できます。なお、AcquireNotify を使っている間は StopNotify を無視します。断った端末も bluetoothd 側では購読中として記録されるため、その端末が去ると所有者の購読カウントが 0 になり、所有者とは関係のない StopNotify が呼ばれるからです。
- **通知の宛先**: bluetoothd は通知を「通知を有効にした全端末」に送ります。そのため、断った 2 台目の端末にも（暗号化済みの）通知パケットは届きます。Mac 版は所有者だけに送れるので、ここは BlueZ の仕様上そろえられません。
- **フォールバック**: AcquireNotify の応答が使えなかった場合、bluetoothd は StartNotify に切り替えます。その場合は購読した端末が分からないので、所有者の切断は `org.bluez.Device1` の `Connected` で監視します。
- **書き込みの再組み立て**: prepared write（分割書き込み）は bluetoothd が自分でキューに貯めて連結し、Execute Write のときに完成値を1回の WriteValue で渡してくるので、それをそのまま転送します。RX 特性に `authorize` フラグは付けません（付けると最初のチャンクで空の値の WriteValue が来ます。また `prepare-authorize` はフラグ名として存在せず、付けるとサービス登録自体が失敗します）。連結されずにオフセット付きで届いた書き込みだけは、続きかどうかを検証したうえで短いデバウンス（100 ミリ秒）のあとにまとめて転送します。
- **MTU の扱い**: スマホへ渡す上限値（limit）は、BlueZ の WriteValue オプション `mtu`（交換済みの ATT MTU）から 3 を引いた値です。通知 1 回に載るのは ATT MTU − 3 バイトで、bluetoothd はそれを超える値を黙って切り詰めるためです（Mac 版の maximumUpdateValueLength と同じ値）。`mtu` がなければ安全側の最小値 20 を使います。
- **広告フラグ**: CoreBluetooth は常に LE General Discoverable として広告しますが、BlueZ はアダプタ自体が「検出可能」のときしかそのフラグを付けません。そのため広告に `Discoverable: true` を明示しています。
- **タイムアウト**: 全体の制限時間 300 秒は Mac 版と同じです。接続待ちは SIGALRM、メインループ内は GLib のタイマで実装しています。

## ライセンスと帰属

このフォルダは MuseDive for Android（Copyright 2026 notef）の `mac-relay/` を Linux に移植したもので、
リポジトリ全体と同じ Apache License 2.0 で配布します。詳しくは [`NOTICE`](NOTICE) とリポジトリ直下の `LICENSE` を見てください。
Meta、Muse 公式、MuseDive 作者とは関係のない、非公式のコミュニティツールです。
