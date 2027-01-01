import importlib.util
from pathlib import Path
import tempfile
import unittest
import unittest.mock


ASSETS = Path(__file__).resolve().parents[1] / "assets"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MEDIA = load_module("portal_android_media", ASSETS / "portal-android-media.py")
BRIDGE = load_module("desktop_bridge_media_check", ASSETS / "portal-desktop-bridge.py")

PICTURE = b"\x89PNG\r\n\x1a\nrest"


class AndroidMprisTests(unittest.TestCase):
    def sample_message(self, **overrides):
        message = {
            "type": "android-media-update",
            "id": "com.spotify.music",
            "package": "com.spotify.music",
            "identity": "Spotify",
            "status": "Playing",
            "title": "Song",
            "artist": "Artist",
            "album": "Album",
            "album_artist": "Album Artist",
            "track_id": "/org/mpris/MediaPlayer2/portal_android/track/0123456789abcdef",
            "duration_ms": 180_000,
            "position_ms": 30_000,
            "rate": 1.0,
            "can_play": True,
            "can_pause": True,
            "can_next": True,
            "can_previous": True,
            "can_seek": True,
            "seeked": False,
            "art_changed": False,
            "art_hash": "",
            "art_url": "",
        }
        message.update(overrides)
        return message

    def test_bus_name_sanitization_and_cap(self):
        self.assertEqual(
            MEDIA.android_bus_name("com.spotify.music"),
            "org.mpris.MediaPlayer2.portal_android_com_spotify_music",
        )
        self.assertEqual(MEDIA.android_bus_name("..."), "org.mpris.MediaPlayer2.portal_android_session")
        long_name = MEDIA.android_bus_name("a" * 300)
        suffix = long_name.removeprefix(MEDIA.ANDROID_MPRIS_PREFIX)
        self.assertEqual(len(suffix), 180)

    def test_players_ignores_mirrored_android_names(self):
        players = BRIDGE.Players.__new__(BRIDGE.Players)
        players.call = unittest.mock.Mock(side_effect=AssertionError("must not call D-Bus"))
        players.added("org.mpris.MediaPlayer2.portal_android_com_spotify_music", ":1.99")
        players.call.assert_not_called()

    def test_track_id_validation(self):
        valid = "/org/mpris/MediaPlayer2/portal_android/track/abc123"
        self.assertEqual(MEDIA.android_track_id("pkg", valid), valid)
        fallback = MEDIA.android_track_id("pkg", "invalid path with spaces")
        self.assertTrue(fallback.startswith("/org/mpris/MediaPlayer2/portal_android/track/"))
        self.assertRegex(fallback, r"^/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+$")

    def test_desktop_entry_lookup(self):
        with tempfile.TemporaryDirectory() as directory:
            self.assertEqual(MEDIA.android_desktop_entry("com.spotify.music", directory), "")
            Path(directory, "portal-android-com.spotify.music.desktop").write_text(
                "[Desktop Entry]\nName=Spotify\n",
                encoding="utf-8",
            )
            entry = MEDIA.android_desktop_entry("com.spotify.music", directory)
            self.assertEqual(entry, "portal-android-com.spotify.music")
            self.assertEqual(MEDIA.android_desktop_name(entry, directory), "Spotify")
            state = MEDIA.android_mpris_state(
                self.sample_message(identity="com.spotify.music"), "", 1.0, directory,
            )
            self.assertEqual((state["identity"], state["desktop_entry"]), ("Spotify", entry))

    def test_compute_position_us(self):
        playing = MEDIA.android_mpris_state(self.sample_message(rate=1.0), "", 10.0)
        self.assertEqual(MEDIA.compute_position_us(playing, 12.5), 32_500_000)

        fast = MEDIA.android_mpris_state(self.sample_message(rate=1.5), "", 10.0)
        self.assertEqual(MEDIA.compute_position_us(fast, 12.0), 33_000_000)

        clamped = MEDIA.android_mpris_state(self.sample_message(duration_ms=35_000, rate=2.0), "", 10.0)
        self.assertEqual(MEDIA.compute_position_us(clamped, 20.0), 35_000_000)

        unclamped = MEDIA.android_mpris_state(self.sample_message(duration_ms=0, rate=1.0), "", 10.0)
        self.assertEqual(MEDIA.compute_position_us(unclamped, 20.0), 40_000_000)

        paused = MEDIA.android_mpris_state(self.sample_message(status="Paused"), "", 10.0)
        self.assertEqual(MEDIA.compute_position_us(paused, 25.0), 30_000_000)

    def test_build_metadata_entries_types(self):
        state = MEDIA.android_mpris_state(self.sample_message(), "file:///tmp/art.png", 1.0)
        entries = MEDIA.build_metadata_entries(state)
        self.assertEqual(entries["mpris:trackid"], ("o", state["track_id"]))
        self.assertEqual(entries["mpris:length"], ("x", 180_000_000))
        self.assertEqual(entries["mpris:artUrl"], ("s", "file:///tmp/art.png"))
        self.assertEqual(entries["xesam:title"], ("s", "Song"))
        self.assertEqual(entries["xesam:artist"], ("as", ["Artist"]))
        self.assertEqual(entries["xesam:album"], ("s", "Album"))
        self.assertEqual(entries["xesam:albumArtist"], ("as", ["Album Artist"]))

    def test_player_diff_properties(self):
        old = MEDIA.android_mpris_state(self.sample_message(), "", 1.0)
        same_pos_moved = MEDIA.android_mpris_state(self.sample_message(position_ms=45_000), "", 5.0)
        self.assertEqual(MEDIA.player_diff_properties(old, same_pos_moved), ([], []))

        changed = MEDIA.android_mpris_state(
            self.sample_message(identity="Spotify Lite", status="Paused", title="Other", can_next=False),
            "",
            5.0,
        )
        root_changed, player_changed = MEDIA.player_diff_properties(old, changed)
        self.assertEqual(root_changed, ["Identity"])
        self.assertCountEqual(player_changed, ["PlaybackStatus", "Metadata", "CanGoNext"])

    def test_art_write_dedup_and_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            manager = MEDIA.AndroidPlayers("unix:path=/nonexistent", unittest.mock.Mock(), directory, None, None)
            url1 = manager.write_art("0123456789abcdef", PICTURE)
            url1_again = manager.write_art("0123456789abcdef", PICTURE)
            self.assertEqual(url1, url1_again)
            url2 = manager.write_art("fedcba9876543210", PICTURE + b"2")
            files_before = sorted(p.name for p in Path(manager.art_dir).iterdir())
            self.assertEqual(files_before, ["0123456789abcdef.png", "fedcba9876543210.png"])

            fake_player = unittest.mock.Mock(state={"art_url": url2})
            manager.players["com.spotify.music"] = fake_player
            manager.cleanup_art()
            files_after = sorted(p.name for p in Path(manager.art_dir).iterdir())
            self.assertEqual(files_after, ["fedcba9876543210.png"])

            manager.remove("com.spotify.music")
            fake_player.close.assert_called_once()
            self.assertEqual(list(Path(manager.art_dir).iterdir()), [])

    def test_seek_and_set_position_commands(self):
        state = MEDIA.android_mpris_state(self.sample_message(position_ms=30_000, duration_ms=60_000), "", 10.0)
        self.assertEqual(
            MEDIA.android_media_command(state, "Seek", (5_000_000,), 12.0),
            {"type": "android-media-command", "id": "com.spotify.music", "command": "seek", "position_ms": 37_000},
        )
        self.assertEqual(
            MEDIA.android_media_command(state, "Seek", (99_000_000,), 12.0),
            {"type": "android-media-command", "id": "com.spotify.music", "command": "seek", "position_ms": 60_000},
        )
        self.assertEqual(
            MEDIA.android_media_command(state, "Seek", (-99_000_000,), 12.0),
            {"type": "android-media-command", "id": "com.spotify.music", "command": "seek", "position_ms": 0},
        )
        self.assertIsNone(
            MEDIA.android_media_command(state, "SetPosition", ("/wrong/track", 10_000_000), 12.0)
        )
        self.assertEqual(
            MEDIA.android_media_command(state, "SetPosition", (state["track_id"], 12_500_000), 12.0),
            {"type": "android-media-command", "id": "com.spotify.music", "command": "seek", "position_ms": 12_500},
        )


if __name__ == "__main__":
    unittest.main()
