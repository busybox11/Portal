"""Mirrors Android MediaSessions from DesktopBridge onto Linux MPRIS2."""

import hashlib
import os
import re
import tempfile
import time
import urllib.parse

BUS = "org.freedesktop.DBus"
BUS_PATH = "/org/freedesktop/DBus"
PROPERTIES = BUS + ".Properties"
MPRIS = "org.mpris.MediaPlayer2"
MPRIS_PATH = "/org/mpris/MediaPlayer2"
PLAYER = MPRIS + ".Player"
ANDROID_MPRIS_PREFIX = MPRIS + ".portal_android_"

ANDROID_MPRIS_INTROSPECTION = f"""<node>
  <interface name="{MPRIS}">
    <method name="Raise"/>
    <method name="Quit"/>
    <property name="CanQuit" type="b" access="read"/>
    <property name="CanRaise" type="b" access="read"/>
    <property name="HasTrackList" type="b" access="read"/>
    <property name="Identity" type="s" access="read"/>
    <property name="DesktopEntry" type="s" access="read"/>
    <property name="SupportedUriSchemes" type="as" access="read"/>
    <property name="SupportedMimeTypes" type="as" access="read"/>
  </interface>
  <interface name="{PLAYER}">
    <method name="Next"/>
    <method name="Previous"/>
    <method name="Pause"/>
    <method name="PlayPause"/>
    <method name="Stop"/>
    <method name="Play"/>
    <method name="Seek"><arg name="Offset" type="x" direction="in"/></method>
    <method name="SetPosition">
      <arg name="TrackId" type="o" direction="in"/>
      <arg name="Position" type="x" direction="in"/>
    </method>
    <method name="OpenUri"><arg name="Uri" type="s" direction="in"/></method>
    <signal name="Seeked"><arg name="Position" type="x"/></signal>
    <property name="PlaybackStatus" type="s" access="read"/>
    <property name="Rate" type="d" access="readwrite"/>
    <property name="Metadata" type="a{{sv}}" access="read"/>
    <property name="Volume" type="d" access="readwrite"/>
    <property name="Position" type="x" access="read"/>
    <property name="MinimumRate" type="d" access="read"/>
    <property name="MaximumRate" type="d" access="read"/>
    <property name="CanGoNext" type="b" access="read"/>
    <property name="CanGoPrevious" type="b" access="read"/>
    <property name="CanPlay" type="b" access="read"/>
    <property name="CanPause" type="b" access="read"/>
    <property name="CanSeek" type="b" access="read"/>
    <property name="CanControl" type="b" access="read"/>
  </interface>
</node>"""


def android_bus_name(session_id):
    """A valid MPRIS2 bus name unique to an Android MediaSession id."""
    safe = re.sub(r"[^A-Za-z0-9_]", "_", str(session_id)).strip("_")[:180]
    return ANDROID_MPRIS_PREFIX + (safe or "session")


def android_track_id(session_id, track_id):
    """A valid D-Bus object path for mpris:trackid."""
    if isinstance(track_id, str) and re.fullmatch(r"/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+", track_id):
        return track_id
    digest = hashlib.sha256(str(session_id).encode("utf-8")).hexdigest()[:16]
    return f"/org/mpris/MediaPlayer2/portal_android/track/{digest}"


def android_desktop_entry(package, applications_dir=None):
    """Desktop entry basename when portal-android-app synced one for this package."""
    if not package or "/" in package:
        return ""
    directory = applications_dir or os.path.expanduser("~/.local/share/applications")
    entry = f"portal-android-{package}"
    return entry if os.path.isfile(os.path.join(directory, entry + ".desktop")) else ""


def android_desktop_name(entry, applications_dir=None):
    """App display name from a synced .desktop entry's Name= line, or empty."""
    if not entry:
        return ""
    directory = applications_dir or os.path.expanduser("~/.local/share/applications")
    path = os.path.join(directory, entry + ".desktop")
    try:
        with open(path, encoding="utf-8") as file:
            for line in file:
                if line.startswith("Name="):
                    return line[5:].strip()
    except OSError:
        return ""
    return ""


def android_mpris_state(message, art_url, now_monotonic, applications_dir=None):
    """Normalized state dict for one mirrored Android MediaSession."""
    session_id = str(message.get("id") or "")
    package = str(message.get("package") or "")
    status = str(message.get("status") or "Stopped")
    if status not in ("Playing", "Paused", "Stopped"):
        status = "Stopped"
    try:
        rate = float(message.get("rate") or 1.0)
    except (TypeError, ValueError):
        rate = 1.0
    if rate <= 0.0:
        rate = 1.0
    duration_ms = max(0, int(message.get("duration_ms") or 0))
    position_ms = max(0, int(message.get("position_ms") or 0))
    if duration_ms > 0:
        position_ms = min(position_ms, duration_ms)
    desktop_entry = android_desktop_entry(package, applications_dir)
    identity = str(message.get("identity") or "")
    if not identity or identity == package:
        identity = android_desktop_name(desktop_entry, applications_dir) or package or "Android media"
    return {
        "id": session_id,
        "package": package,
        "identity": identity,
        "desktop_entry": desktop_entry,
        "status": status,
        "title": str(message.get("title") or ""),
        "artist": str(message.get("artist") or ""),
        "album": str(message.get("album") or ""),
        "album_artist": str(message.get("album_artist") or ""),
        "track_id": android_track_id(session_id, message.get("track_id")),
        "duration_us": duration_ms * 1000,
        "position_us": position_ms * 1000,
        "position_at": float(now_monotonic),
        "rate": rate,
        "can_play": bool(message.get("can_play", True)),
        "can_pause": bool(message.get("can_pause", True)),
        "can_next": bool(message.get("can_next", False)),
        "can_previous": bool(message.get("can_previous", False)),
        "can_seek": bool(message.get("can_seek", False)),
        "art_url": art_url if isinstance(art_url, str) else "",
    }


def compute_position_us(state, now_monotonic):
    """Current playback position in microseconds, extrapolated while playing."""
    position_us = max(0, int(state.get("position_us") or 0))
    if state.get("status") == "Playing":
        elapsed = max(0.0, float(now_monotonic) - float(state.get("position_at") or 0.0))
        rate = float(state.get("rate") or 1.0)
        if rate <= 0.0:
            rate = 1.0
        position_us += int(elapsed * 1_000_000 * rate)
    duration_us = int(state.get("duration_us") or 0)
    if duration_us > 0:
        position_us = min(position_us, duration_us)
    return position_us


def build_metadata_entries(state):
    """MPRIS Metadata dictionary entries as {key: (dbus_signature, value)}."""
    entries = {"mpris:trackid": ("o", state["track_id"])}
    if state.get("duration_us", 0) > 0:
        entries["mpris:length"] = ("x", int(state["duration_us"]))
    if state.get("art_url"):
        entries["mpris:artUrl"] = ("s", state["art_url"])
    if state.get("title"):
        entries["xesam:title"] = ("s", state["title"])
    if state.get("artist"):
        entries["xesam:artist"] = ("as", [state["artist"]])
    if state.get("album"):
        entries["xesam:album"] = ("s", state["album"])
    if state.get("album_artist"):
        entries["xesam:albumArtist"] = ("as", [state["album_artist"]])
    return entries


def player_diff_properties(old_state, new_state):
    """Changed property names on org.mpris.MediaPlayer2 and .Player (never Position)."""
    root_changed = []
    if old_state.get("identity") != new_state.get("identity"):
        root_changed.append("Identity")
    if old_state.get("desktop_entry") != new_state.get("desktop_entry"):
        root_changed.append("DesktopEntry")

    player_changed = []
    mapping = (
        ("status", "PlaybackStatus"),
        ("rate", "Rate"),
        ("can_next", "CanGoNext"),
        ("can_previous", "CanGoPrevious"),
        ("can_play", "CanPlay"),
        ("can_pause", "CanPause"),
        ("can_seek", "CanSeek"),
    )
    for key, prop in mapping:
        if old_state.get(key) != new_state.get(key):
            player_changed.append(prop)
    if build_metadata_entries(old_state) != build_metadata_entries(new_state):
        player_changed.append("Metadata")
    return root_changed, player_changed


def android_media_command(state, method, args, now_monotonic):
    """Build the bridge message for an MPRIS2 Player method call, or None."""
    simple = {
        "Play": "play",
        "Pause": "pause",
        "PlayPause": "play_pause",
        "Stop": "stop",
        "Next": "next",
        "Previous": "previous",
    }
    if method in simple:
        return {"type": "android-media-command", "id": state["id"], "command": simple[method]}
    if method == "Seek":
        offset_us = int(args[0])
        current_us = compute_position_us(state, now_monotonic)
        target_us = max(0, current_us + offset_us)
        duration_us = int(state.get("duration_us") or 0)
        if duration_us > 0:
            target_us = min(target_us, duration_us)
        return {
            "type": "android-media-command",
            "id": state["id"],
            "command": "seek",
            "position_ms": target_us // 1000,
        }
    if method == "SetPosition":
        track_id, position_us = args
        if track_id != state["track_id"]:
            return None
        target_us = max(0, int(position_us))
        duration_us = int(state.get("duration_us") or 0)
        if duration_us > 0:
            target_us = min(target_us, duration_us)
        return {
            "type": "android-media-command",
            "id": state["id"],
            "command": "seek",
            "position_ms": target_us // 1000,
        }
    return None


class AndroidPlayer:
    """One Android MediaSession published on its own D-Bus connection."""

    def __init__(self, session_address, link, state, info, Gio, GLib):
        self.link = link
        self.state = state
        self.Gio = Gio
        self.GLib = GLib
        self.bus_name = android_bus_name(state["id"])
        flags = Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION
        self.bus = Gio.DBusConnection.new_for_address_sync(session_address, flags, None, None)
        # Closing one player must never take down portal-desktop-bridge.
        self.bus.set_exit_on_close(False)
        self.registrations = []
        try:
            for interface in (MPRIS, PLAYER):
                self.registrations.append(self.bus.register_object(
                    MPRIS_PATH,
                    info.lookup_interface(interface),
                    self.method_call,
                    self.get_property,
                    self.set_property,
                ))
            reply = self.bus.call_sync(
                BUS, BUS_PATH, BUS, "RequestName",
                GLib.Variant("(su)", (self.bus_name, 4)),
                None, Gio.DBusCallFlags.NONE, 2000, None,
            )
            if reply.unpack()[0] != 1:
                raise RuntimeError(f"bus name {self.bus_name} already owned")
        except Exception:
            self.close()
            raise

    def variant(self, kind, value):
        return self.GLib.Variant(kind, value)

    def metadata_variant(self, state):
        return self.variant("a{sv}", {
            key: self.variant(sig, value)
            for key, (sig, value) in build_metadata_entries(state).items()
        })

    def property_variant(self, interface, name):
        if interface == MPRIS:
            return {
                "CanQuit": self.variant("b", False),
                "CanRaise": self.variant("b", False),
                "HasTrackList": self.variant("b", False),
                "Identity": self.variant("s", self.state["identity"]),
                "DesktopEntry": self.variant("s", self.state["desktop_entry"]),
                "SupportedUriSchemes": self.variant("as", []),
                "SupportedMimeTypes": self.variant("as", []),
            }.get(name)
        if interface == PLAYER:
            return {
                "PlaybackStatus": self.variant("s", self.state["status"]),
                "Rate": self.variant("d", self.state["rate"]),
                "Metadata": self.metadata_variant(self.state),
                "Volume": self.variant("d", 1.0),
                "Position": self.variant("x", compute_position_us(self.state, time.monotonic())),
                "MinimumRate": self.variant("d", 1.0),
                "MaximumRate": self.variant("d", 1.0),
                "CanGoNext": self.variant("b", self.state["can_next"]),
                "CanGoPrevious": self.variant("b", self.state["can_previous"]),
                "CanPlay": self.variant("b", self.state["can_play"]),
                "CanPause": self.variant("b", self.state["can_pause"]),
                "CanSeek": self.variant("b", self.state["can_seek"]),
                "CanControl": self.variant("b", True),
            }.get(name)
        return None

    def get_property(self, connection, sender, path, interface, name):
        return self.property_variant(interface, name)

    def set_property(self, connection, sender, path, interface, name, value):
        return True

    def method_call(self, connection, sender, path, interface, method, args, invocation):
        if interface == MPRIS and method in ("Raise", "Quit"):
            invocation.return_value(None)
            return
        if interface == PLAYER and method == "OpenUri":
            invocation.return_value(None)
            return
        if interface == PLAYER:
            command = android_media_command(self.state, method, args.unpack(), time.monotonic())
            if command is not None:
                try:
                    self.link.send(command)
                except OSError:
                    os._exit(0)
            invocation.return_value(None)
            return
        invocation.return_dbus_error("org.freedesktop.DBus.Error.UnknownMethod", method)

    def apply(self, new_state, seeked):
        old_state = self.state
        self.state = new_state
        root_changed, player_changed = player_diff_properties(old_state, new_state)
        if root_changed:
            changed = {name: self.property_variant(MPRIS, name) for name in root_changed}
            self.bus.emit_signal(
                None, MPRIS_PATH, PROPERTIES, "PropertiesChanged",
                self.variant("(sa{sv}as)", (MPRIS, changed, [])),
            )
        if player_changed:
            changed = {name: self.property_variant(PLAYER, name) for name in player_changed}
            self.bus.emit_signal(
                None, MPRIS_PATH, PROPERTIES, "PropertiesChanged",
                self.variant("(sa{sv}as)", (PLAYER, changed, [])),
            )
        if seeked:
            self.bus.emit_signal(
                None, MPRIS_PATH, PLAYER, "Seeked",
                self.variant("(x)", (compute_position_us(new_state, time.monotonic()),)),
            )

    def close(self):
        for registration in self.registrations:
            try:
                self.bus.unregister_object(registration)
            except Exception:
                pass
        self.registrations.clear()
        try:
            self.bus.call_sync(
                BUS, BUS_PATH, BUS, "ReleaseName",
                self.GLib.Variant("(s)", (self.bus_name,)),
                None, self.Gio.DBusCallFlags.NONE, 1000, None,
            )
        except Exception:
            pass
        try:
            self.bus.close_sync(None)
        except Exception:
            pass


class AndroidPlayers:
    """Publishes Android MediaSessions from DesktopBridge as Linux MPRIS2 players."""

    def __init__(self, session_address, link, runtime, Gio, GLib):
        self.session_address = session_address
        self.link = link
        self.Gio = Gio
        self.GLib = GLib
        self.info = Gio.DBusNodeInfo.new_for_xml(ANDROID_MPRIS_INTROSPECTION) if Gio is not None else None
        self.art_dir = tempfile.mkdtemp(prefix="portal-android-mpris.", dir=runtime)
        self.players = {}  # session_id -> AndroidPlayer

    def write_art(self, art_hash, picture):
        if not picture:
            return ""
        safe_hash = art_hash if isinstance(art_hash, str) and re.fullmatch(r"[A-Za-z0-9_-]{8,64}", art_hash) else (
            hashlib.sha256(picture).hexdigest()[:16]
        )
        path = os.path.join(self.art_dir, f"{safe_hash}.png")
        if not os.path.exists(path):
            tmp = path + ".tmp"
            with open(tmp, "wb") as file:
                file.write(picture)
            os.replace(tmp, path)
        return "file://" + urllib.parse.quote(path)

    def cleanup_art(self):
        referenced = set()
        prefix = "file://" + urllib.parse.quote(self.art_dir) + "/"
        for player in self.players.values():
            art_url = player.state.get("art_url") or ""
            if art_url.startswith(prefix):
                referenced.add(urllib.parse.unquote(art_url[len(prefix):]))
        try:
            for entry in os.listdir(self.art_dir):
                if entry.endswith(".png") and entry not in referenced:
                    try:
                        os.unlink(os.path.join(self.art_dir, entry))
                    except OSError:
                        pass
        except OSError:
            pass

    def resolve_art_url(self, message, picture, existing):
        if message.get("art_changed"):
            if picture:
                return self.write_art(message.get("art_hash"), picture)
            raw_url = message.get("art_url") or ""
            if isinstance(raw_url, str) and raw_url.startswith(("https://", "http://")):
                return raw_url
            return ""
        return existing.state.get("art_url", "") if existing is not None else ""

    def update(self, message, picture):
        session_id = str(message.get("id") or "")
        if not session_id:
            return
        existing = self.players.get(session_id)
        art_url = self.resolve_art_url(message, picture, existing)
        state = android_mpris_state(message, art_url, time.monotonic())
        if existing is not None:
            existing.apply(state, bool(message.get("seeked")))
        else:
            try:
                self.players[session_id] = AndroidPlayer(
                    self.session_address, self.link, state, self.info, self.Gio, self.GLib,
                )
            except Exception as error:
                print(f"portal-desktop-bridge: could not publish {session_id}: {error}", flush=True)
        if message.get("art_changed"):
            self.cleanup_art()

    def remove(self, session_id):
        player = self.players.pop(str(session_id or ""), None)
        if player is not None:
            player.close()
            self.cleanup_art()

    def clear(self):
        players = list(self.players.values())
        self.players.clear()
        for player in players:
            player.close()
        self.cleanup_art()
