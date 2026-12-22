#!/bin/bash
# Portions translated from MuseDive for Android (mac-relay/start.command),
# Copyright 2026 notef. Licensed under the Apache License, Version 2.0.
# Linux port Copyright 2026 karuta88.
# SPDX-License-Identifier: Apache-2.0
#
# Linux counterpart of ../mac-relay/start.command (MuseDive for Android).
# The Python relay needs no build step; this script only prepares the
# ADB forward and runs it.
set -euo pipefail
cd "$(dirname "$0")"
export PATH="$HOME/Android/Sdk/platform-tools:/usr/lib/android-sdk/platform-tools:$PATH"
serial="${ANDROID_SERIAL:-}"
if [[ -z "$serial" ]]; then
    echo "Enter the USB serial from Android Settings → About phone → Serial number."
    echo "Android の「デバイス情報」でシリアル番号を確認して入力してください。"
    read -r serial
fi
[[ "$serial" =~ ^[A-Za-z0-9._-]+$ ]] || exit 1
if [[ "${1:-}" == --probe && "$serial" != emulator-5556 ]]; then exit 1; fi
# Dependency checks with copy-paste fixes, before adb is used for anything.
# This relay is often run from a fresh Ubuntu live USB, where nothing from
# a previous session persists.
missing=0
if ! command -v adb >/dev/null 2>&1; then
    echo "adb が見つかりません。次で入ります: sudo apt install -y adb"
    missing=1
fi
if ! python3 -c "import dbus, gi" >/dev/null 2>&1; then
    echo "Python の dbus / gi モジュールがありません。次で入ります: sudo apt install -y python3-dbus python3-gi"
    missing=1
fi
if [[ "${1:-}" != --probe ]] && ! systemctl is-active --quiet bluetooth 2>/dev/null; then
    echo "Bluetooth サービス (bluetoothd) が動いていません。次で入れて起動します:"
    echo "  sudo apt install -y bluetooth && sudo systemctl start bluetooth"
    missing=1
fi
if [[ "$missing" != 0 ]]; then
    echo "まとめて入れる場合: sudo apt update && sudo apt install -y adb python3-dbus python3-gi bluetooth"
    exit 1
fi
if [[ "$(adb -s "$serial" get-state)" != device ]]; then
    echo "Connect USB and authorize this computer. USB デバッグを許可してください。"
    exit 1
fi
port=$(adb -s "$serial" forward tcp:0 localabstract:gg.neighbor.musedive.setup.v1)
trap 'adb -s "$serial" forward --remove "tcp:$port" >/dev/null 2>&1 || true' EXIT
echo "Android で「貼り付けて開始」を押し、案内に従って Muse で MG-mac を追加してください。"
python3 Relay.py "$port" "${1:-}"
echo "Check MuseDive on Android. Android の MuseDive で接続を確認してください。"
