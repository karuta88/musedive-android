#!/usr/bin/env python3
# Portions translated from MuseDive for Android (mac-relay/Relay.swift),
# Copyright 2026 notef. Licensed under the Apache License, Version 2.0.
# Linux port Copyright 2026 karuta88.
# SPDX-License-Identifier: Apache-2.0
#
# MuseDive setup relay for Linux (BlueZ).
#
# This is a Linux port of the macOS relay in ../mac-relay/Relay.swift of
# MuseDive for Android (https://github.com/notef-neighbor/musedive-android,
# Copyright notef, Apache-2.0). It mirrors the Swift version's behaviour:
#
#   * It bridges a TCP pipe (an `adb forward` to the phone's abstract socket
#     "gg.neighbor.musedive.setup.v1") to a BLE GATT peripheral.
#   * It contains NO cryptography and NEVER sees the SDK token. The phone
#     performs the encrypted pairing itself; this relay only moves bytes.
#
# Pipe protocol (identical to the Swift version):
#   * On connect the phone sends 4 bytes "MD01".
#   * Phone -> relay frames: 2-byte big-endian length + payload (<= 160 bytes).
#     Length 0 or 65535 means "finished"; the value is the pairing result
#     (0 = success).
#   * Relay -> phone frames: word(length) + word(limit) + payload, where
#     limit = clamp(central's maximum update value length, 20, 160).
#     The maximum update value length is ATT_MTU - 3 (what CoreBluetooth's
#     maximumUpdateValueLength reports); bluetoothd truncates notifications
#     to that size, so the phone must never chunk larger.
#
# BLE peripheral (BlueZ GATT server instead of CoreBluetooth):
#   * Service  7fdd3d1c-38ea-46cf-8b46-314ecf5f240c
#   * RX char  4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01 (write, write-without-response)
#   * TX char  d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c (read, notify)
#   * Advertises the service UUID with local name "MG-mac".
#   * Single owner: the first central that subscribes or writes owns the
#     session. Subscriptions go through AcquireNotify, which names the
#     subscribing device; other centrals are refused, and bluetoothd closes
#     the owner's notify socket when it unsubscribes or disconnects.
#     Advertising stops on the first subscribe.
#   * Overall timeout: 300 seconds.
#
# Known differences from CoreBluetooth (see README.md for details):
#   * bluetoothd sends every notification to all centrals that enabled
#     notifications, so a refused second central still receives the
#     (encrypted) packets; CoreBluetooth can target the owner alone.
#   * CoreBluetooth reports when the controller is ready for the next
#     notification; BlueZ has no such callback, so notifications are paced
#     with a small timer.
#   * The central's maximum update value length is the BlueZ WriteValue
#     "mtu" option (the exchanged ATT MTU) minus 3 when present, otherwise
#     the safe minimum 20.
#   * Long (prepared) writes are queued and reassembled by bluetoothd, which
#     delivers the complete value in one WriteValue on Execute Write. The
#     characteristic must not carry the "authorize" flag: with it, bluetoothd
#     sends an empty authorization WriteValue for the first chunk.

import json
import os
import signal
import socket
import sys
import threading
import time

import dbus
import dbus.mainloop.glib
import dbus.service
from gi.repository import GLib

BLUEZ_SERVICE = "org.bluez"
GATT_MANAGER_IFACE = "org.bluez.GattManager1"
ADV_MANAGER_IFACE = "org.bluez.LEAdvertisingManager1"
GATT_SERVICE_IFACE = "org.bluez.GattService1"
GATT_CHRC_IFACE = "org.bluez.GattCharacteristic1"
ADV_IFACE = "org.bluez.LEAdvertisement1"
DEVICE_IFACE = "org.bluez.Device1"
ADAPTER_IFACE = "org.bluez.Adapter1"
DBUS_PROP_IFACE = "org.freedesktop.DBus.Properties"
DBUS_OM_IFACE = "org.freedesktop.DBus.ObjectManager"

APP_PATH = "/io/github/karuta88/musediverelay"
SERVICE_PATH = APP_PATH + "/service0"
RX_PATH = SERVICE_PATH + "/char0"
TX_PATH = SERVICE_PATH + "/char1"
ADV_PATH = APP_PATH + "/advertisement0"

SERVICE_UUID = "7fdd3d1c-38ea-46cf-8b46-314ecf5f240c"
RX_UUID = "4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01"
TX_UUID = "d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c"
LOCAL_NAME = "MG-mac"

MAX_WRITE = 8192          # maximum reassembled prepared/long write (Swift: 8192)
MAX_QUEUE = 512           # maximum queued notifications (Swift: 512)
MAX_FRAME = 160           # maximum pipe payload per frame (Swift: 160)
TIMEOUT_SECONDS = 300     # overall timeout (Swift: alarm(300))
NOTIFY_PACE_MS = 10       # pacing between notifications (no BlueZ backpressure signal)
PARTIAL_FLUSH_MS = 100    # debounce for partial (offset) writes without prepare


def word(value):
    """2-byte big-endian word, as in the Swift relay."""
    return bytes([(value >> 8) & 0xFF, value & 0xFF])


def clamp_limit(limit):
    return min(160, max(20, int(limit)))


def notify_limit(options):
    """Largest notification payload for the writing central.

    BlueZ's "mtu" option is the exchanged ATT MTU. A notification carries
    ATT_MTU - 3 value bytes (1 opcode + 2 handle), and bluetoothd silently
    truncates longer values, so that is the limit the phone must chunk to.
    """
    mtu = options.get("mtu")
    if mtu is None:
        return 20
    return int(mtu) - 3


def fail(message):
    sys.stderr.write(message + "\n")
    sys.stderr.flush()
    raise SystemExit(1)


# --------------------------------------------------------------------------
# D-Bus error types mirroring the ATT results used by the Swift relay.
# --------------------------------------------------------------------------

class NotPermittedException(dbus.exceptions.DBusException):
    _dbus_error_name = "org.bluez.Error.NotPermitted"


class InvalidOffsetException(dbus.exceptions.DBusException):
    _dbus_error_name = "org.bluez.Error.InvalidOffset"


class InvalidValueLengthException(dbus.exceptions.DBusException):
    _dbus_error_name = "org.bluez.Error.InvalidValueLength"


class FailedException(dbus.exceptions.DBusException):
    _dbus_error_name = "org.bluez.Error.Failed"


# --------------------------------------------------------------------------
# TCP pipe to the phone (through `adb forward`).
# --------------------------------------------------------------------------

class Pipe:
    def __init__(self, sock):
        self.sock = sock

    @staticmethod
    def connect(port):
        """Connect and check the "MD01" greeting. Returns None on failure."""
        try:
            sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        except OSError:
            return None
        pipe = Pipe(sock)
        if pipe.read_exact(4) != b"MD01":
            try:
                sock.close()
            except OSError:
                pass
            return None
        sock.settimeout(None)
        return pipe

    def read_exact(self, count):
        data = bytearray()
        while len(data) < count:
            try:
                part = self.sock.recv(count - len(data))
            except OSError:
                return None
            if not part:
                return None
            data += part
        return bytes(data)

    def next_word(self):
        data = self.read_exact(2)
        if data is None:
            return None
        return data[0] * 256 + data[1]

    def try_send(self, data):
        """Send all bytes; False if the USB pipe is gone."""
        try:
            self.sock.sendall(data)
        except OSError:
            return False
        return True

    def send(self, data):
        # Only for the probe, outside the main loop. Inside D-Bus handlers
        # use try_send so the main loop can quit cleanly.
        if not self.try_send(data):
            fail("USB disconnected.")

    @staticmethod
    def frame(data, limit):
        return word(len(data)) + word(clamp_limit(limit)) + data

    def write(self, data, limit):
        self.send(self.frame(data, limit))

    def probe(self):
        """--probe mode: same exchange as the Swift relay's probe()."""
        self.send(word(0))
        self.write(b'{"action":"get_device_info"}', 20)
        body = bytearray()
        for index in range(255):
            size = self.next_word()
            if size is None or not (4 <= size <= 20):
                fail("Invalid response.")
            data = self.read_exact(size)
            if data is None or data[0] != 254 or data[1] != index:
                fail("Invalid response.")
            body += data[3:]
            if index + 1 == data[2]:
                try:
                    info = json.loads(bytes(body).decode("utf-8"))
                except (ValueError, UnicodeDecodeError):
                    fail("Invalid device info.")
                if not isinstance(info, dict) or info.get("type") != "device_info" \
                        or "sdk_token" in info:
                    fail("Invalid device info.")
                print("Relay discovery passed.")
                return
        fail("Too many packets.")


# --------------------------------------------------------------------------
# BlueZ GATT application objects.
# --------------------------------------------------------------------------

class BluezObject(dbus.service.Object):
    """dbus.service.Object with the get_path() helper the BlueZ examples use.

    dbus-python's Object has no get_path(); without this every call below
    fails with AttributeError before anything is registered.
    """

    def __init__(self, bus, path):
        super().__init__(bus, path)
        self.path = path

    def get_path(self):
        return dbus.ObjectPath(self.path)


class Application(BluezObject):
    def __init__(self, bus):
        super().__init__(bus, APP_PATH)
        self.services = []

    def add_service(self, service):
        self.services.append(service)

    @dbus.service.method(DBUS_OM_IFACE, out_signature="a{oa{sa{sv}}}")
    def GetManagedObjects(self):
        response = {}
        for service in self.services:
            response[service.get_path()] = service.get_properties()
            for characteristic in service.characteristics:
                response[characteristic.get_path()] = characteristic.get_properties()
        return response


class Service(BluezObject):
    def __init__(self, bus, path, uuid, primary=True):
        super().__init__(bus, path)
        self.uuid = uuid
        self.primary = primary
        self.characteristics = []

    def add_characteristic(self, characteristic):
        self.characteristics.append(characteristic)

    def get_properties(self):
        return {
            GATT_SERVICE_IFACE: {
                "UUID": dbus.String(self.uuid),
                "Primary": dbus.Boolean(self.primary),
                "Includes": dbus.Array([], signature="o"),
            }
        }

    @dbus.service.method(DBUS_PROP_IFACE, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface_name):
        if interface_name != GATT_SERVICE_IFACE:
            raise dbus.exceptions.DBusException(
                "Unknown interface", name="org.freedesktop.DBus.Error.UnknownInterface")
        return self.get_properties()[GATT_SERVICE_IFACE]

    @dbus.service.method(DBUS_PROP_IFACE, in_signature="ss", out_signature="v")
    def Get(self, interface_name, property_name):
        props = self.GetAll(interface_name)
        if property_name not in props:
            raise dbus.exceptions.DBusException(
                "Unknown property", name="org.freedesktop.DBus.Error.UnknownProperty")
        return props[property_name]


class Characteristic(BluezObject):
    def __init__(self, bus, path, uuid, flags, service_path):
        super().__init__(bus, path)
        self.uuid = uuid
        self.flags = flags
        self.service_path = service_path
        self.value = bytearray()
        self.notifying = False

    def get_properties(self):
        return {
            GATT_CHRC_IFACE: {
                "Service": dbus.ObjectPath(self.service_path),
                "UUID": dbus.String(self.uuid),
                "Flags": dbus.Array(self.flags, signature="s"),
                "Value": dbus.Array(self.value, signature="y"),
                "Notifying": dbus.Boolean(self.notifying),
            }
        }

    @dbus.service.signal(DBUS_PROP_IFACE, signature="sa{sv}as")
    def PropertiesChanged(self, interface_name, changed, invalidated):
        pass

    @dbus.service.method(DBUS_PROP_IFACE, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface_name):
        if interface_name != GATT_CHRC_IFACE:
            raise dbus.exceptions.DBusException(
                "Unknown interface", name="org.freedesktop.DBus.Error.UnknownInterface")
        return self.get_properties()[GATT_CHRC_IFACE]

    @dbus.service.method(DBUS_PROP_IFACE, in_signature="ss", out_signature="v")
    def Get(self, interface_name, property_name):
        props = self.GetAll(interface_name)
        if property_name not in props:
            raise dbus.exceptions.DBusException(
                "Unknown property", name="org.freedesktop.DBus.Error.UnknownProperty")
        return props[property_name]


class RxCharacteristic(Characteristic):
    """Central -> relay -> phone. Write / write-without-response.

    Long (prepared) writes need no handling here: bluetoothd queues the
    Prepare Write chunks itself, merges contiguous ones, and on Execute Write
    delivers the complete value in a single WriteValue with offset 0, which
    is forwarded to the phone as is.

    Do not add the "authorize" flag. BlueZ rejects unknown flags such as
    "prepare-authorize" (RegisterApplication then fails), and with
    "authorize" it sends an empty WriteValue for the first chunk.

    A write that still arrives with a non-zero offset (a prepared write that
    bluetoothd could not merge) is reassembled against the pending value
    (offset == buffered length appends, anything else is an invalid offset)
    and flushed after a short debounce.
    """

    def __init__(self, bus, relay):
        super().__init__(bus, RX_PATH, RX_UUID,
                         ["write", "write-without-response"],
                         SERVICE_PATH)
        self.relay = relay
        self.buffer = bytearray()
        self.flush_source = None

    def _assemble(self, data, offset):
        if offset == 0:
            assembled = bytearray(data)
        elif offset == len(self.buffer):
            assembled = self.buffer + bytearray(data)
        else:
            raise InvalidOffsetException("Write offset does not continue the pending value.")
        if len(assembled) > MAX_WRITE:
            raise InvalidValueLengthException("Write exceeds %d bytes." % MAX_WRITE)
        self.buffer = assembled

    def _check_owner(self, device):
        owner = self.relay.owner
        if owner is not None and device and device != owner:
            raise NotPermittedException("Another central owns this session.")

    def _flush_partial(self):
        self.flush_source = None
        if self.buffer:
            data = bytes(self.buffer)
            self.buffer = bytearray()
            # No MTU is known for a debounce-flushed partial write; the
            # minimum limit (20) is always safe for the phone to reassemble.
            self.relay.forward_write(data, 20)
        return False

    @dbus.service.method(GATT_CHRC_IFACE, in_signature="aya{sv}")
    def WriteValue(self, value, options):
        data = bytes(bytearray(value))
        device = str(options.get("device", ""))
        offset = int(options.get("offset", 0))

        if not data:
            raise NotPermittedException("Empty write.")
        self._check_owner(device)

        if offset:
            # Unmerged partial write: reassemble and debounce-flush.
            self._assemble(data, offset)
            self.relay.set_owner(device)
            if self.flush_source is not None:
                GLib.source_remove(self.flush_source)
            self.flush_source = GLib.timeout_add(PARTIAL_FLUSH_MS, self._flush_partial)
            return

        # A complete value: a simple write, or the reassembled value that
        # bluetoothd delivers on Execute Write after prepared writes.
        if len(data) > MAX_WRITE:
            raise InvalidValueLengthException("Write exceeds %d bytes." % MAX_WRITE)
        if self.flush_source is not None:
            GLib.source_remove(self.flush_source)
            self.flush_source = None
        self.buffer = bytearray()
        self.relay.set_owner(device)
        self.relay.forward_write(data, notify_limit(options))


class TxCharacteristic(Characteristic):
    """Relay -> central. Read / notify. Holds the last notified value.

    Notifications use AcquireNotify: because the NotifyAcquired property is
    present, bluetoothd calls AcquireNotify (not StartNotify) when a central
    enables notifications, passing that central's device path and MTU, and
    hands over one end of a SOCK_SEQPACKET pair. Each packet written to it
    becomes one notification. bluetoothd closes its end when that central
    unsubscribes or disconnects, which is the per-central equivalent of
    CoreBluetooth's didUnsubscribeFrom.

    StartNotify / StopNotify stay as a fallback: bluetoothd uses them if the
    AcquireNotify reply is unusable.
    """

    def __init__(self, bus, relay):
        super().__init__(bus, TX_PATH, TX_UUID, ["read", "notify"], SERVICE_PATH)
        self.relay = relay
        self.notify_sock = None      # our end of the AcquireNotify pair
        self._notify_watch = None

    def get_properties(self):
        props = super().get_properties()
        # Only the presence of this property matters to bluetoothd.
        props[GATT_CHRC_IFACE]["NotifyAcquired"] = dbus.Boolean(self.notify_sock is not None)
        return props

    def send_notification(self, data):
        """Notify the subscribed central. False means try again later."""
        self.value = bytearray(data)
        if self.notify_sock is None:
            # StartNotify fallback: a Value change is a notification.
            self.PropertiesChanged(
                GATT_CHRC_IFACE, {"Value": dbus.Array(self.value, signature="y")}, [])
            return True
        try:
            self.notify_sock.send(data)
        except BlockingIOError:
            return False             # socket buffer full: retry after the pace timer
        except OSError:
            return False             # closed: the watch reports the unsubscribe
        return True

    @dbus.service.method(GATT_CHRC_IFACE, in_signature="a{sv}", out_signature="hq")
    def AcquireNotify(self, options):
        device = str(options.get("device", ""))
        mtu = int(options.get("mtu", 23))
        # org.bluez.Error.Failed is the one error after which bluetoothd
        # neither retries nor falls back to StartNotify.
        if self.notify_sock is not None or not self.relay.accept_subscriber(device):
            raise FailedException("Another central owns this session.")
        mine, theirs = socket.socketpair(socket.AF_UNIX, socket.SOCK_SEQPACKET)
        mine.setblocking(False)
        handle = dbus.types.UnixFd(theirs)   # dup()s the descriptor
        theirs.close()                       # so bluetoothd holds the only copy
        self.notify_sock = mine
        self.notifying = True
        # bluetoothd never writes to this socket: readable means EOF.
        self._notify_watch = GLib.io_add_watch(
            mine.fileno(), GLib.PRIORITY_DEFAULT,
            GLib.IO_IN | GLib.IO_HUP | GLib.IO_ERR, self._on_notify_closed)
        # Run after the reply has been sent, as the subscribe callback does
        # D-Bus calls of its own.
        GLib.idle_add(self._subscribed)
        return handle, dbus.UInt16(mtu)

    def _subscribed(self):
        self.relay.on_subscribe()
        return False

    def _on_notify_closed(self, fd, condition):
        try:
            if self.notify_sock.recv(1):
                return True          # unexpected data from bluetoothd: ignore
        except BlockingIOError:
            return True
        except OSError:
            pass
        self.notify_sock.close()
        self.notify_sock = None
        self._notify_watch = None
        self.notifying = False
        self.relay.on_unsubscribe()
        return False

    @dbus.service.method(GATT_CHRC_IFACE, in_signature="a{sv}", out_signature="ay")
    def ReadValue(self, options):
        device = str(options.get("device", ""))
        offset = int(options.get("offset", 0))
        owner = self.relay.owner
        # The Swift relay only serves reads to the owning central; before any
        # write there is no owner and reads are refused.
        if owner is None or (device and device != owner):
            raise NotPermittedException("Read not permitted.")
        last = self.relay.last
        if offset > len(last):
            raise NotPermittedException("Read offset beyond the last value.")
        return dbus.Array(last[offset:], signature="y")

    @dbus.service.method(GATT_CHRC_IFACE)
    def StartNotify(self):
        if self.notifying:
            return
        self.notifying = True
        self.relay.on_subscribe()

    @dbus.service.method(GATT_CHRC_IFACE)
    def StopNotify(self):
        if self.notify_sock is not None:
            # With AcquireNotify the owner's socket is the only reliable
            # signal. bluetoothd stores a refused central's CCC as enabled
            # without counting it, so when that central leaves it decrements
            # the owner's count to 0 and calls StopNotify, which says
            # nothing about the owner.
            return
        if not self.notifying:
            return
        self.notifying = False
        self.relay.on_unsubscribe()


class Advertisement(BluezObject):
    def __init__(self, bus):
        super().__init__(bus, ADV_PATH)

    def get_properties(self):
        return {
            ADV_IFACE: {
                "Type": dbus.String("peripheral"),
                "ServiceUUIDs": dbus.Array([SERVICE_UUID], signature="s"),
                "LocalName": dbus.String(LOCAL_NAME),
                # CoreBluetooth always advertises as LE General Discoverable.
                # BlueZ only does so while the adapter itself is discoverable
                # (normally only while the Bluetooth settings panel is open),
                # so request the flag explicitly.
                "Discoverable": dbus.Boolean(True),
            }
        }

    @dbus.service.method(DBUS_PROP_IFACE, in_signature="s", out_signature="a{sv}")
    def GetAll(self, interface_name):
        if interface_name != ADV_IFACE:
            raise dbus.exceptions.DBusException(
                "Unknown interface", name="org.freedesktop.DBus.Error.UnknownInterface")
        return self.get_properties()[ADV_IFACE]

    @dbus.service.method(DBUS_PROP_IFACE, in_signature="ss", out_signature="v")
    def Get(self, interface_name, property_name):
        props = self.GetAll(interface_name)
        if property_name not in props:
            raise dbus.exceptions.DBusException(
                "Unknown property", name="org.freedesktop.DBus.Error.UnknownProperty")
        return props[property_name]

    @dbus.service.method(ADV_IFACE)
    def Release(self):
        pass


# --------------------------------------------------------------------------
# Relay state machine (the Swift `Relay` class).
# --------------------------------------------------------------------------

class Relay:
    def __init__(self, bus, pipe, adapter_path):
        self.bus = bus
        self.pipe = pipe
        self.adapter_path = adapter_path
        self.owner = None            # D-Bus device path of the owning central
        self.subscribed = False
        self.queue = []              # pending notification payloads
        self.last = bytearray()      # last notified value (served to TX reads)
        self.result = None           # pairing result once the phone finishes
        self.exit_code = 0
        self.mainloop = None
        self.advertising = False
        self._pace_source = None
        self._finish_scheduled = False
        self._finished = False
        self._owner_watch = None

        self.app = Application(bus)
        service = Service(bus, SERVICE_PATH, SERVICE_UUID)
        self.rx = RxCharacteristic(bus, self)
        self.tx = TxCharacteristic(bus, self)
        service.add_characteristic(self.rx)
        service.add_characteristic(self.tx)
        self.app.add_service(service)
        self.advertisement = Advertisement(bus)

    # -- lifecycle ---------------------------------------------------------

    def start(self):
        adapter = self.bus.get_object(BLUEZ_SERVICE, self.adapter_path)
        gatt_manager = dbus.Interface(adapter, GATT_MANAGER_IFACE)
        gatt_manager.RegisterApplication(
            self.app.get_path(), {},
            reply_handler=self._on_app_registered,
            error_handler=lambda e: self._fail_from_main(
                "Cannot publish setup service (%s)." % bluez_error(e)))
        reader = threading.Thread(target=self._pipe_reader, daemon=True)
        reader.start()

    def _on_app_registered(self):
        adapter = self.bus.get_object(BLUEZ_SERVICE, self.adapter_path)
        adv_manager = dbus.Interface(adapter, ADV_MANAGER_IFACE)
        adv_manager.RegisterAdvertisement(
            self.advertisement.get_path(), {},
            reply_handler=self._on_adv_registered,
            error_handler=lambda e: self._fail_from_main(
                "Cannot advertise (%s)." % bluez_error(e)))

    def _on_adv_registered(self):
        self.advertising = True
        # Same signal the Swift relay sends when advertising starts: one
        # zero word tells MuseDive the relay is up.
        if not self.pipe.try_send(word(0)):
            self._fail_from_main("USB disconnected.")
            return
        print("Open Muse on this Android phone and add MG-mac. Keep USB connected.")
        sys.stdout.flush()

    def finish(self, code):
        # The first outcome wins (a disconnect can be reported twice: by
        # Device1.Connected and by StopNotify).
        if self._finished:
            return
        self._finished = True
        self.exit_code = code
        if self.mainloop is not None:
            self.mainloop.quit()

    def _fail_from_main(self, message):
        sys.stderr.write(message + "\n")
        sys.stderr.flush()
        self.finish(1)

    # -- pipe side -----------------------------------------------------------

    def _pipe_reader(self):
        while True:
            size = self.pipe.next_word()
            if size is None:
                GLib.idle_add(self._fail_from_main, "Android closed the setup window.")
                return
            if size == 0 or size == 65535:
                GLib.idle_add(self._on_result, size)
                return
            if size > MAX_FRAME:
                GLib.idle_add(self._fail_from_main, "Android closed the setup window.")
                return
            data = self.pipe.read_exact(size)
            if data is None:
                GLib.idle_add(self._fail_from_main, "Android closed the setup window.")
                return
            GLib.idle_add(self._enqueue, data)

    def _enqueue(self, data):
        if len(self.queue) >= MAX_QUEUE:
            self._fail_from_main("Notification queue full.")
            return False
        self.queue.append(data)
        self.drain()
        return False

    def _on_result(self, size):
        self.result = size
        self.drain()
        return False

    def forward_write(self, data, limit):
        # Runs in the main loop (called from WriteValue).
        if not self.pipe.try_send(Pipe.frame(data, limit)):
            self._fail_from_main("USB disconnected.")

    # -- BLE side ------------------------------------------------------------

    def accept_subscriber(self, device):
        """Swift: the first central to subscribe (or write) owns the session."""
        if self.owner is not None and device and device != self.owner:
            return False
        self.set_owner(device)
        return True

    def set_owner(self, device):
        """Record the owning central and watch for its disconnect."""
        if not device or self.owner is not None:
            return
        self.owner = device
        # The AcquireNotify socket already reports the owner's unsubscribe
        # and disconnect. Device1.Connected covers the StartNotify fallback,
        # where bluetoothd calls StopNotify only when the *last* subscriber
        # leaves.
        self._owner_watch = self.bus.add_signal_receiver(
            self._on_owner_properties,
            signal_name="PropertiesChanged",
            dbus_interface=DBUS_PROP_IFACE,
            bus_name=BLUEZ_SERVICE,
            path=device)

    def _on_owner_properties(self, interface, changed, invalidated):
        if interface != DEVICE_IFACE or "Connected" not in changed:
            return
        if not bool(changed["Connected"]):
            self.on_owner_disconnected()

    def on_owner_disconnected(self):
        if self.result is not None:
            self.finish(0 if self.result == 0 else 1)
        else:
            self._fail_from_main("Muse disconnected. Restart pairing to try again.")

    def on_subscribe(self):
        # With AcquireNotify the owner is already set from the subscribing
        # device. In the StartNotify fallback BlueZ does not say who
        # subscribed; ownership is then enforced on reads and writes.
        self.subscribed = True
        if self.advertising:
            self.advertising = False
            try:
                adapter = self.bus.get_object(BLUEZ_SERVICE, self.adapter_path)
                adv_manager = dbus.Interface(adapter, ADV_MANAGER_IFACE)
                adv_manager.UnregisterAdvertisement(self.advertisement.get_path())
            except dbus.exceptions.DBusException:
                pass
        self.drain()

    def on_unsubscribe(self):
        self.subscribed = False
        self.on_owner_disconnected()

    def drain(self):
        if not self.subscribed or self._pace_source is not None:
            self._maybe_finish()
            return
        if not self.queue:
            self._maybe_finish()
            return
        data = self.queue[0]
        if self.tx.send_notification(data):
            self.queue.pop(0)
            self.last = bytearray(data)
        if self.queue:
            # CoreBluetooth calls back when it is ready for the next value;
            # BlueZ has no such signal, so pace the queue with a short timer
            # (which also retries a send the socket could not take).
            self._pace_source = GLib.timeout_add(NOTIFY_PACE_MS, self._drain_step)
        else:
            self._maybe_finish()

    def _drain_step(self):
        self._pace_source = None
        self.drain()
        return False

    def _maybe_finish(self):
        if self.result is not None and not self.queue and not self._finish_scheduled:
            self._finish_scheduled = True
            GLib.timeout_add_seconds(2, self._finish_with_result)

    def _finish_with_result(self):
        self.finish(0 if self.result == 0 else 1)
        return False


# --------------------------------------------------------------------------
# Setup helpers and main.
# --------------------------------------------------------------------------

def bluez_error(error):
    """'org.bluez.Error.X: message' for a D-Bus error, for diagnostics."""
    try:
        return "%s: %s" % (error.get_dbus_name(), error.get_dbus_message())
    except AttributeError:
        return str(error)


def find_adapter(bus):
    """(adapter path or None, number of adapters BlueZ knows).

    Prefers an adapter that can be an LE peripheral. BlueZ lists
    "peripheral" in Adapter1.Roles exactly when the controller supports LE
    advertising, which is what `btmgmt info` shows as "advertising" under
    "supported settings", so no manual btmgmt check is needed.
    """
    manager = dbus.Interface(bus.get_object(BLUEZ_SERVICE, "/"), DBUS_OM_IFACE)
    objects = manager.GetManagedObjects()
    adapters = 0
    unknown = None
    for path in sorted(objects):
        interfaces = objects[path]
        if ADAPTER_IFACE not in interfaces:
            continue
        adapters += 1
        if GATT_MANAGER_IFACE not in interfaces or ADV_MANAGER_IFACE not in interfaces:
            continue
        roles = interfaces[ADAPTER_IFACE].get("Roles")
        if roles is None:
            unknown = unknown or path      # BlueZ without Roles: cannot tell
        elif "peripheral" in [str(role) for role in roles]:
            return path, adapters
    return unknown, adapters


def advertising_slots(bus, adapter_path):
    """Free LE advertising instances, or None if BlueZ does not say."""
    props = dbus.Interface(bus.get_object(BLUEZ_SERVICE, adapter_path), DBUS_PROP_IFACE)
    try:
        return int(props.Get(ADV_MANAGER_IFACE, "SupportedInstances"))
    except dbus.exceptions.DBusException:
        return None


def open_bluetooth():
    """Connect to bluetoothd and pick a usable adapter, or exit with a hint.

    Runs before waiting for the phone, so an unusable PC is reported before
    anything is started on Android.
    """
    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    try:
        bus = dbus.SystemBus()
    except dbus.exceptions.DBusException:
        fail("Cannot reach the system D-Bus (is bluetoothd running?).")
    try:
        adapter_path, adapters = find_adapter(bus)
    except dbus.exceptions.DBusException as error:
        fail("Cannot talk to bluetoothd (%s).\n"
             "bluetoothd に接続できません。sudo systemctl start bluetooth を試してください。"
             % bluez_error(error))
    if adapters == 0:
        fail("No Bluetooth adapter found. Check `rfkill list` and that the adapter is plugged in.\n"
             "Bluetooth アダプタが見つかりません。rfkill list でブロックされていないか確認してください。")
    if adapter_path is None:
        fail("No Bluetooth adapter here can advertise as an LE peripheral "
             "(`btmgmt info` would not list \"advertising\" under supported settings).\n"
             "この PC の Bluetooth は LE ペリフェラル（広告）に対応していません。"
             "対応する USB アダプタ（Bluetooth 4.0 以降）を使ってください。")
    if not ensure_powered(bus, adapter_path):
        fail("Enable Bluetooth and allow Bluetooth access on this computer.\n"
             "Bluetooth をオンにしてください（bluetoothctl power on / rfkill unblock bluetooth）。")
    if advertising_slots(bus, adapter_path) == 0:
        fail("No free LE advertising slot on this adapter. Stop other programs that advertise over Bluetooth.\n"
             "広告スロットに空きがありません。Bluetooth で広告している他のプログラムを止めてください。")
    return bus, adapter_path


def ensure_powered(bus, adapter_path):
    props = dbus.Interface(bus.get_object(BLUEZ_SERVICE, adapter_path), DBUS_PROP_IFACE)
    try:
        powered = props.Get(ADAPTER_IFACE, "Powered")
    except dbus.exceptions.DBusException:
        return False
    if powered:
        return True
    try:
        props.Set(ADAPTER_IFACE, "Powered", dbus.Boolean(True))
    except dbus.exceptions.DBusException:
        return False
    return True


def main(argv):
    signal.signal(signal.SIGPIPE, signal.SIG_IGN)

    def _alarm(signum, frame):
        sys.stderr.write("Timed out.\n")
        os._exit(1)

    signal.signal(signal.SIGALRM, _alarm)
    signal.alarm(TIMEOUT_SECONDS)

    args = [a for a in argv[1:] if a != ""]
    if not args:
        fail("Missing forwarded port.")
    try:
        port = int(args[0])
    except ValueError:
        fail("Missing forwarded port.")
    probe_mode = "--probe" in args[1:]

    bus = adapter_path = None
    if not probe_mode:
        bus, adapter_path = open_bluetooth()

    print("Waiting for MuseDive on Android…")
    sys.stdout.flush()
    deadline = time.monotonic() + TIMEOUT_SECONDS
    pipe = None
    while pipe is None:
        pipe = Pipe.connect(port)
        if pipe is None:
            if time.monotonic() > deadline:
                fail("Timed out waiting for MuseDive.")
            time.sleep(0.4)

    if probe_mode:
        pipe.probe()
        return 0

    relay = Relay(bus, pipe, adapter_path)
    mainloop = GLib.MainLoop()
    relay.mainloop = mainloop

    def _on_timeout():
        relay._fail_from_main("Timed out.")
        return False

    # The SIGALRM above covers the connect phase; this GLib timer is the
    # in-main-loop equivalent of the Swift relay's alarm(300).
    GLib.timeout_add_seconds(TIMEOUT_SECONDS, _on_timeout)
    relay.start()
    mainloop.run()
    return relay.exit_code


if __name__ == "__main__":
    sys.exit(main(sys.argv))
