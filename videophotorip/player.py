"""Playback on a background thread, so the window never freezes."""
from __future__ import annotations

import threading
import time

from PySide6.QtCore import QObject, Signal

from .video import EPS, VideoError, VideoReader

PREVIEW_SIDE = 1600  # while moving; paused frames are shown at full resolution


class Player(QObject):
    opened = Signal(float)              # duration
    frame = Signal(object, float)       # RGB array, time
    playing = Signal(bool)
    grabbed = Signal(object, float)     # full-resolution RGB array, time
    sharpest = Signal(bool)             # whether a better frame was found
    failed = Signal(str)

    def __init__(self):
        super().__init__()
        self._commands: list[tuple] = []
        self._wake = threading.Condition()
        self._reader: VideoReader | None = None
        self._is_playing = False
        self._clock = 0.0               # perf_counter() value at video time 0
        self._ui_ready = threading.Event()
        self._ui_ready.set()
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def send(self, name: str, *args):
        """Queue a command: open, play, pause, seek, step, sharpest, grab, quit."""
        with self._wake:
            if name == "seek" and self._commands and self._commands[-1][0] == "seek":
                self._commands.pop()    # only the newest slider position matters
            self._commands.append((name, *args))
            self._wake.notify()

    def frame_shown(self):
        """The window calls this after each frame, so that frames can't pile up."""
        self._ui_ready.set()

    def shutdown(self):
        self.send("quit")
        self._thread.join(5)

    def _loop(self):
        while True:
            with self._wake:
                if not self._commands:
                    self._wake.wait(self._time_to_next() if self._is_playing else None)
                command = self._commands.pop(0) if self._commands else None
            try:
                if command is None:
                    if self._is_playing and self._time_to_next() <= 0:
                        self._advance()
                elif command[0] == "quit":
                    break
                elif command[0] == "open":
                    self._open(command[1])
                elif self._reader:
                    getattr(self, "_" + command[0])(*command[1:])
            except VideoError as e:
                self.failed.emit(str(e))
            except Exception as e:
                self._set_playing(False)
                self.failed.emit(f"Something went wrong reading this video.\n\n{e}")
        if self._reader:
            self._reader.close()

    def _time_to_next(self):
        due = self._clock + self._reader.time + 1 / self._reader.fps
        return max(0.0, due - time.perf_counter())

    def _advance(self):
        if not self._reader.next():
            self._pause()
            return
        late = time.perf_counter() - (self._clock + self._reader.time)
        if late > 0.5:                  # can't keep up: slow down, don't jump
            self._clock += late
        if self._ui_ready.is_set():
            self._show(PREVIEW_SIDE)

    def _show(self, max_side=None):
        self._ui_ready.clear()
        self.frame.emit(self._reader.image(max_side), self._reader.time)

    def _set_playing(self, value):
        if value != self._is_playing:
            self._is_playing = value
            self.playing.emit(value)

    def _open(self, path):
        reader = VideoReader(path)      # on failure the old video stays open
        if self._reader:
            self._reader.close()
        self._reader = reader
        self._set_playing(False)
        self.opened.emit(reader.duration)
        self._show()

    def _play(self):
        if not self._reader.next():     # at the end: start again
            self._reader.seek(0)
        self._clock = time.perf_counter() - self._reader.time
        self._set_playing(True)
        self._show(PREVIEW_SIDE)

    def _pause(self, shown=None):
        """Stop on the frame the user was looking at, if `shown` gives its time."""
        self._set_playing(False)
        if shown is not None and abs(shown - self._reader.time) > EPS:
            self._reader.seek(shown)
        self._show()

    def _seek(self, t):
        self._reader.seek(t)
        self._clock = time.perf_counter() - self._reader.time
        self._show(PREVIEW_SIDE if self._is_playing else None)

    def _step(self, direction, shown):
        if self._is_playing:
            self._pause(shown)
        if direction > 0:
            self._reader.next()
        else:
            self._reader.previous()
        self._show()

    def _sharpest(self, shown):
        self._pause(shown)
        found = self._reader.seek_sharpest()
        self._show()
        self.sharpest.emit(found)

    def _grab(self, shown):
        self._pause(shown)
        self.grabbed.emit(self._reader.image(), self._reader.time)
