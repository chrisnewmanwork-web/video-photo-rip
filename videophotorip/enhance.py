"""Turning a video frame into a photo: AI upscaling, then a finishing pass."""
from __future__ import annotations

import logging
from pathlib import Path

import cv2
import numpy as np
import onnxruntime as ort

MODEL = Path(__file__).parent / "models" / "realesr-general-x4v3.onnx"
MODEL_SCALE = 4
TILE = 256   # part of each tile that is kept
MARGIN = 32  # extra context around it, so that tiles join invisibly
LUMA = np.array([0.299, 0.587, 0.114], np.float32)

log = logging.getLogger(__name__)


class Cancelled(Exception):
    pass


class Upscaler:
    """Real-ESRGAN, on the graphics card when possible, otherwise the CPU."""

    def __init__(self, force_cpu: bool = False):
        self._session = None
        if not force_cpu and "DmlExecutionProvider" in ort.get_available_providers():
            try:
                self._session = self._load("DmlExecutionProvider")
            except Exception:
                log.warning("Graphics card unavailable, using CPU", exc_info=True)
        if self._session is None:
            self._session = self._load("CPUExecutionProvider")

    @staticmethod
    def _load(provider):
        options = ort.SessionOptions()
        if provider == "DmlExecutionProvider":  # both are required by DirectML
            options.enable_mem_pattern = False
            options.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        # Passed as bytes so that install paths with any characters work.
        return ort.InferenceSession(MODEL.read_bytes(), options, providers=[provider])

    @property
    def device(self) -> str:
        on_gpu = self._session.get_providers()[0] == "DmlExecutionProvider"
        return "graphics card" if on_gpu else "processor"

    def _run(self, tile):
        try:
            out = self._session.run(None, {"input": tile})[0]
            if np.isfinite(out).all():
                return out
            raise RuntimeError("model returned invalid numbers")
        except Exception:
            if self._session.get_providers()[0] != "DmlExecutionProvider":
                raise
            log.warning("Graphics card failed, switching to CPU", exc_info=True)
            self._session = self._load("CPUExecutionProvider")
            return self._session.run(None, {"input": tile})[0]

    def upscale(self, image: np.ndarray, scale: int, progress=lambda fraction: None,
                cancelled=lambda: False) -> np.ndarray:
        """Enlarge an RGB uint8 image by 2 or 4."""
        height, width = image.shape[:2]
        rows, cols = -(-height // TILE), -(-width // TILE)
        # Every tile is the same size, which graphics cards handle much faster.
        padded = cv2.copyMakeBorder(image, MARGIN, rows * TILE - height + MARGIN,
                                    MARGIN, cols * TILE - width + MARGIN, cv2.BORDER_REPLICATE)
        out = np.empty((height * scale, width * scale, 3), np.uint8)
        size = TILE + 2 * MARGIN
        for i in range(rows * cols):
            if cancelled():
                raise Cancelled
            y, x = (i // cols) * TILE, (i % cols) * TILE
            tile = padded[y:y + size, x:x + size].astype(np.float32) / 255
            big = self._run(np.ascontiguousarray(tile.transpose(2, 0, 1)[None]))[0]
            big = self._restore_truth(np.ascontiguousarray(big.transpose(1, 2, 0)), tile)
            if scale != MODEL_SCALE:
                big = cv2.resize(big, (size * scale, size * scale), interpolation=cv2.INTER_AREA)
            m = MARGIN * scale
            h, w = min(TILE, height - y) * scale, min(TILE, width - x) * scale
            out[y * scale:y * scale + h, x * scale:x * scale + w] = (
                np.clip(big[m:m + h, m:m + w], 0, 1) * 255 + 0.5).astype(np.uint8)
            progress((i + 1) / (rows * cols))
        return out

    @staticmethod
    def _restore_truth(big, tile):
        """Correct the model's small colour shifts against the real frame, and
        mix in a little of the real texture so that skin doesn't look plastic."""
        full = (big.shape[1], big.shape[0])
        plain = cv2.resize(tile, full, interpolation=cv2.INTER_CUBIC)
        big = cv2.addWeighted(big, 0.85, plain, 0.15, 0)
        small = cv2.resize(big, (tile.shape[1], tile.shape[0]), interpolation=cv2.INTER_AREA)
        drift = cv2.GaussianBlur(tile - small, (0, 0), 4)
        return big + cv2.resize(drift, full, interpolation=cv2.INTER_LINEAR)


def choose_scale(image: np.ndarray) -> int:
    """4x normally; 2x for footage that is already larger than Full HD."""
    return 4 if max(image.shape[:2]) <= 1920 else 2


def finish(image: np.ndarray, strength: float, scale: int = 1) -> np.ndarray:
    """A restrained photo edit: white balance, light, clarity, colour, sharpening.

    Every correction is measured from the picture and capped, so that a frame
    that is meant to be dark or warm stays that way. `strength` 1 is natural.
    """
    if strength <= 0:
        return image
    height, width = image.shape[:2]
    shrink = min(1.0, 1024 / max(height, width))
    small = cv2.resize(image, (max(1, round(width * shrink)), max(1, round(height * shrink))),
                       interpolation=cv2.INTER_AREA).astype(np.float32) / 255
    curves = _measure_curves(small, strength)
    small_toned = np.stack([np.interp(small[..., c], np.linspace(0, 1, 256), curves[c])
                            for c in range(3)], axis=2).astype(np.float32)
    # Edge-preserving base layer: boosting what differs from it adds depth
    # without halos around strong edges.
    base = _guided_blur(small_toned @ LUMA, radius=max(4, max(small.shape) // 40))

    radius = 0.5 * scale
    pad = int(4 * radius) + 2
    rng = np.random.default_rng(0)
    out = np.empty_like(image)
    strip = 512  # work in strips: a 33-megapixel photo in floats is over 1 GB
    for top in range(0, height, strip):
        bottom = min(top + strip, height)
        y0, y1 = max(0, top - pad), min(height, bottom + pad)
        part = np.stack([curves[c][image[y0:y1, :, c]] for c in range(3)], axis=2)
        luma = part @ LUMA

        map_y = np.repeat(((np.arange(y0, y1, dtype=np.float32) + 0.5) * base.shape[0] / height
                           - 0.5)[:, None], width, axis=1)
        map_x = np.repeat(((np.arange(width, dtype=np.float32) + 0.5) * base.shape[1] / width
                           - 0.5)[None], y1 - y0, axis=0)
        local = cv2.remap(base, map_x, map_y, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REPLICATE)
        midtones = 4 * luma * (1 - luma)
        change = 0.22 * strength * np.clip(luma - local, -0.15, 0.15) * midtones
        change += np.clip(0.35 * strength * (luma - cv2.GaussianBlur(luma, (0, 0), radius)),
                          -0.06, 0.06)
        # Very fine grain keeps smooth areas from looking synthetic or banding.
        change += rng.normal(0, 0.003, luma.shape).astype(np.float32)

        # Vibrance: muted colours gain more than ones that are already strong.
        spread = part.max(axis=2) - part.min(axis=2)
        vibrance = 1 + 0.14 * strength * (1 - np.minimum(spread * 1.5, 1))
        part = luma[..., None] + (part - luma[..., None]) * vibrance[..., None]
        part += change[..., None]
        out[top:bottom] = (np.clip(part[top - y0:bottom - y0], 0, 1) * 255 + 0.5).astype(np.uint8)
    return out


def _measure_curves(small, strength):
    """One 256-entry lookup curve per channel: white balance plus light."""
    amount = min(strength, 1.5)
    low, high = small.min(axis=2), small.max(axis=2)
    neutral = (high - low < 0.2) & (low > 0.15) & (high < 0.95)
    gains = np.ones(3)
    if neutral.mean() > 0.05:
        means = small[neutral].mean(axis=0)
        gains = np.clip((means.mean() / means) ** (0.5 * amount), 0.94, 1.06)

    luma = np.minimum(small * gains, 1) @ LUMA.astype(np.float64)
    black, white = np.percentile(luma, (0.2, 99.8))
    black = min(black, 0.04) * min(amount, 1)
    stretch = 1 + (np.clip(1 / max(white - black, 0.1), 1, 1.15) - 1) * min(amount, 1)
    if white < 0.3:  # a night scene or a fade: leave it dark
        stretch = 1.0
    median = float(np.clip((np.median(luma) - black) * stretch, 0.02, 0.98))
    gamma = np.clip(np.log(0.45) / np.log(median), 1 - 0.15 * amount, 1 + 0.08 * amount)

    x = np.linspace(0, 1, 256)
    curves = []
    for gain in gains:
        y = np.clip((x * gain - black) * stretch, 0, 1) ** gamma
        y += 0.03 * amount * np.sin(2 * np.pi * (y - 0.5)) / 2  # gentle S-curve
        curves.append(np.clip(y, 0, 1).astype(np.float32))
    return curves


def _guided_blur(x, radius, eps=0.01):
    size = (2 * radius + 1, 2 * radius + 1)
    mean = cv2.blur(x, size)
    variance = cv2.blur(x * x, size) - mean * mean
    a = variance / (variance + eps)
    return cv2.blur(a, size) * x + cv2.blur(mean * (1 - a), size)
