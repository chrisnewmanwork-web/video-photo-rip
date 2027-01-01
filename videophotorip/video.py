"""Frame-accurate video reading, with colours converted to ordinary sRGB."""
from __future__ import annotations

from collections import deque

import av
import cv2
import numpy as np

UNSPECIFIED = 2  # FFmpeg's "unknown" value for colour matrix
TRC_PQ, TRC_HLG = 16, 18
EPS = 1e-6
SDR_WHITE_NITS = 203.0

BT2020_TO_709 = np.array([[1.6605, -0.5876, -0.0728],
                          [-0.1246, 1.1329, -0.0083],
                          [-0.0182, -0.1006, 1.1187]], np.float32)


class VideoError(Exception):
    """A problem with the file, worded for the user."""


class VideoReader:
    """Steps through a video one exact frame at a time.

    `current` is the decoded frame and `time` its position in seconds.
    Not thread safe: use each instance from one thread.
    """

    def __init__(self, path: str):
        try:
            self._container = av.open(path)
        except (av.error.FFmpegError, OSError) as e:
            raise VideoError("This file couldn't be opened as a video.") from e
        try:
            stream = self._container.streams.best("video")
            if stream is None:
                raise VideoError("This file has no video in it.")
            self._stream = stream
            stream.codec_context.thread_type = "AUTO"
            self.fps = float(stream.average_rate or stream.guessed_rate or 25)
            self._start = float((stream.start_time or 0) * stream.time_base)
            if stream.duration:
                self.duration = float(stream.duration * stream.time_base)
            else:
                self.duration = (self._container.duration or 0) / av.time_base
            self.current = None
            self.time = 0.0
            self._pending: deque = deque()
            self._last_time = None
            self._frames = self._decode()
            if not self.next():
                raise VideoError("No pictures could be read from this video.")
        except Exception:
            self._container.close()
            raise

    def close(self):
        self._container.close()

    def _decode(self):
        """Yield (time, frame), passing over damaged parts of the file."""
        packets = self._container.demux(self._stream)
        while True:
            try:
                packet = next(packets, None)
            except av.error.FFmpegError:
                return  # truncated file: treat as the end
            if packet is None:
                return
            try:
                frames = packet.decode()
            except av.error.FFmpegError:
                continue
            for frame in frames:
                if frame.pts is not None:
                    t = float(frame.pts * frame.time_base) - self._start
                elif self._last_time is not None:
                    t = self._last_time + 1 / self.fps
                else:
                    t = 0.0
                self._last_time = t
                yield t, frame

    def _pull(self):
        return self._pending.popleft() if self._pending else next(self._frames, None)

    def next(self) -> bool:
        """Advance one frame. Returns False at the end, keeping the last frame."""
        item = self._pull()
        if item is None:
            return False
        self.time, self.current = item
        return True

    def previous(self) -> bool:
        before = self.time
        self.seek(before - 1e-4)
        return self.time < before

    def seek(self, t: float):
        """Show the frame on screen at time `t`, or the nearest one there is."""
        t = max(t, 0.0)
        back = 0.0
        while True:
            # Some files land after the requested point, so back off and retry.
            at = max(t - back, 0.0)
            offset = int((at + self._start) / float(self._stream.time_base))
            try:
                self._container.seek(offset, stream=self._stream, backward=True)
            except av.error.FFmpegError:
                self._container.seek(0)
            self._pending.clear()
            self._last_time = None
            self._frames = self._decode()
            found = next(self._frames, None)
            if (found and found[0] <= t + EPS) or at == 0:
                break
            back = back * 2 + 1
        if found is None:
            return
        while (following := next(self._frames, None)) is not None:
            if following[0] > t + EPS:
                self._pending.append(following)
                break
            found = following
        self.time, self.current = found

    def image(self, max_side: int | None = None) -> np.ndarray:
        """The current frame as an 8-bit sRGB array, upright, square pixels."""
        return to_srgb(self.current, self._stream.sample_aspect_ratio, max_side)

    def seek_sharpest(self, window: float = 0.4) -> bool:
        """Move to the crispest frame of the same shot within `window` seconds.

        Returns False, staying put, if nothing nearby is clearly better.
        """
        origin = self.time
        here_thumb, here_score = _sharpness(self.current)
        best, best_time = here_score * 1.05, None
        self.seek(origin - window)
        while self.time <= origin + window:
            if abs(self.time - origin) > EPS:
                thumb, score = _sharpness(self.current)
                same_shot = np.abs(thumb - here_thumb).mean() < 25
                if same_shot and score > best:
                    best, best_time = score, self.time
            if not self.next():
                break
        self.seek(origin if best_time is None else best_time)
        return best_time is not None


def _sharpness(frame):
    gray = frame.reformat(format="gray").to_ndarray()
    thumb = cv2.resize(gray, (32, 18), interpolation=cv2.INTER_AREA).astype(np.float32)
    # A little smoothing first, so noise doesn't count as detail.
    edges = cv2.Laplacian(cv2.GaussianBlur(gray, (0, 0), 1.0), cv2.CV_32F)
    return thumb, float(edges.var())


def to_srgb(frame, pixel_aspect=None, max_side=None) -> np.ndarray:
    width, height = frame.width, frame.height
    if pixel_aspect and pixel_aspect > 0:
        width = round(width * float(pixel_aspect))
    if max_side and max(width, height) > max_side:
        scale = max_side / max(width, height)
        width, height = max(1, round(width * scale)), max(1, round(height * scale))

    matrix = int(frame.colorspace)
    if matrix == UNSPECIFIED and frame.height >= 720:
        matrix = 1  # untagged HD video is BT.709 by convention
    trc = int(frame.color_trc)
    hdr = trc in (TRC_PQ, TRC_HLG)
    image = frame.reformat(width=width, height=height, interpolation="BICUBIC",
                           format="rgb48le" if hdr else "rgb24",
                           src_colorspace=matrix).to_ndarray()
    if hdr:
        image = _tone_map(image, trc)
    turns = round(frame.rotation / 90) % 4
    if turns:
        image = np.rot90(image, turns)
    return np.ascontiguousarray(image)


def _pq_to_linear(v):
    m1, m2, c1, c2, c3 = 0.1593017578125, 78.84375, 0.8359375, 18.8515625, 18.6875
    p = v ** (1 / m2)
    return (np.maximum(p - c1, 0) / (c2 - c3 * p)) ** (1 / m1) * 10000 / SDR_WHITE_NITS


def _hlg_to_linear(v):
    a, b, c = 0.17883277, 0.28466892, 0.55991073
    return np.where(v <= 0.5, v * v / 3, (np.exp((v - c) / a) + b) / 12)


_codes = np.linspace(0, 1, 65536)
_TO_LINEAR = {TRC_PQ: _pq_to_linear(_codes).astype(np.float32),
              TRC_HLG: _hlg_to_linear(_codes).astype(np.float32)}
_lin = np.linspace(0, 1, 16384)
_TO_SRGB = np.round(255 * np.where(_lin <= 0.0031308, _lin * 12.92,
                                   1.055 * _lin ** (1 / 2.4) - 0.055)).astype(np.uint8)
del _codes, _lin


def _tone_map(rgb16, trc):
    """Bring HDR (HLG or PQ) down to sRGB, rolling highlights off smoothly."""
    linear = _TO_LINEAR[trc][rgb16]
    if trc == TRC_HLG:
        # The standard's system gamma for a 1000-nit display.
        luma = linear @ np.array([0.2627, 0.6780, 0.0593], np.float32)
        linear *= (np.maximum(luma, 1e-6) ** 0.2 * (1000 / SDR_WHITE_NITS))[..., None]
    linear = np.maximum(cv2.transform(linear, BT2020_TO_709), 0)
    peak = np.maximum(linear.max(axis=2), 1e-6)
    knee = 0.5
    rolled = knee + (1 - knee) * (1 - np.exp(-(peak - knee) / (1 - knee)))
    linear *= np.where(peak > knee, rolled / peak, 1)[..., None]
    return _TO_SRGB[(np.minimum(linear, 1) * 16383).astype(np.uint16)]
