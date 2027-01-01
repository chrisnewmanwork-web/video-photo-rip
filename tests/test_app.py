import os
import time
from fractions import Fraction

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")

import av
import cv2
import numpy as np
import pytest
from PySide6.QtWidgets import QApplication

from videophotorip.enhance import Cancelled, FaceKeeper, Upscaler, find_faces, finish
from videophotorip.video import VideoError, VideoReader, _tone_map, TRC_HLG, TRC_PQ
from videophotorip.window import MainWindow, clock

FPS, COUNT = 25, 60


def level(i):
    return 20 + i * 3


@pytest.fixture(scope="session")
def clip(tmp_path_factory):
    """60 frames, each a distinct grey, long GOP with B-frames. Non-ASCII name."""
    path = str(tmp_path_factory.mktemp("v") / "clip é 日本.mp4")
    with av.open(path, "w") as out:
        s = out.add_stream("mpeg4", rate=FPS, options={"g": "30", "bf": "2"})
        s.width, s.height, s.pix_fmt, s.bit_rate = 320, 192, "yuv420p", 4_000_000
        for i in range(COUNT):
            f = av.VideoFrame.from_ndarray(np.full((192, 320, 3), level(i), np.uint8), "rgb24")
            f.pts, f.time_base = i, Fraction(1, FPS)
            out.mux(s.encode(f))
        out.mux(s.encode())
    return path


def index(reader_or_image):
    image = reader_or_image if isinstance(reader_or_image, np.ndarray) else reader_or_image.image()
    return round((float(image.mean()) - 20) / 3)


def test_forward_and_backward_are_frame_exact(clip):
    r = VideoReader(clip)
    seen = [index(r)]
    while r.next():
        seen.append(index(r))
    assert seen == list(range(COUNT))
    back = [index(r)]
    while r.previous():
        back.append(index(r))
    assert back == list(reversed(range(COUNT)))


def test_seek(clip):
    r = VideoReader(clip)
    for i in (37, 3, 59, 0, 30, 29):
        r.seek((i + 0.5) / FPS)
        assert index(r) == i
        r.seek(i / FPS)
        assert index(r) == i
    r.seek(999)
    assert index(r) == COUNT - 1
    r.seek(0.4)
    r.next()
    assert index(r) == 11


def test_not_a_video(tmp_path):
    bad = tmp_path / "x.mp4"
    bad.write_bytes(b"hello")
    with pytest.raises(VideoError):
        VideoReader(str(bad))


def test_finds_sharpest_frame_in_same_shot(tmp_path):
    rng = np.random.default_rng(1)
    scene = cv2.resize(rng.integers(60, 200, (24, 40, 3), np.uint8), (320, 192),
                       interpolation=cv2.INTER_NEAREST)
    path = str(tmp_path / "s.avi")
    with av.open(path, "w") as out:
        s = out.add_stream("mjpeg", rate=FPS)
        s.width, s.height, s.pix_fmt = 320, 192, "yuvj420p"
        for i in range(20):
            img = scene if i == 8 else cv2.GaussianBlur(scene, (0, 0), 3)
            if i >= 14:                 # a different, sharper shot
                img = 255 - cv2.resize(scene[::4, ::4], (320, 192), interpolation=cv2.INTER_NEAREST) // 8
            out.mux(s.encode(av.VideoFrame.from_ndarray(np.ascontiguousarray(img), "rgb24")))
        out.mux(s.encode())
    r = VideoReader(path)
    r.seek(10.5 / FPS)
    assert r.seek_sharpest()
    assert round(r.time * FPS) == 8
    assert not r.seek_sharpest()
    assert round(r.time * FPS) == 8


@pytest.mark.parametrize("trc", [TRC_HLG, TRC_PQ])
def test_hdr_is_neutral_monotonic_and_in_range(trc):
    ramp = np.repeat(np.linspace(0, 65535, 256).astype(np.uint16)[None, :, None], 3, axis=2)
    out = _tone_map(ramp, trc)[0].astype(int)
    assert np.ptp(out, axis=1).max() <= 1
    assert (np.diff(out[:, 1]) >= 0).all()
    assert out[0, 0] == 0 and out[-1, 0] >= 250
    # Diffuse white (75% HLG / 58% PQ) should look bright but not clipped.
    white = out[192 if trc == TRC_HLG else 148, 0]
    assert 215 <= white <= 245


@pytest.fixture(scope="session")
def photo():
    y, x = np.mgrid[0:150, 0:300].astype(np.float32)
    img = np.stack([x / 300, y / 150, 0.5 + 0.3 * np.sin(x / 9) * np.sin(y / 7)], 2)
    return (img * 255).astype(np.uint8)


@pytest.mark.parametrize("scale", [2, 4])
def test_upscale_keeps_picture_and_has_no_seams(photo, scale):
    big = Upscaler(force_cpu=True).upscale(photo, scale)
    assert big.shape == (150 * scale, 300 * scale, 3)
    small = cv2.resize(big, (300, 150), interpolation=cv2.INTER_AREA).astype(int)
    diff = np.abs(small - photo)
    assert diff.mean() < 3
    column = np.abs(np.diff(big.astype(int), axis=1)).mean(axis=(0, 2))
    seam = 256 * scale - 1              # where the two tiles meet
    assert column[seam] < column[seam - 40:seam + 40].max() * 1.5


def test_upscale_can_be_cancelled(photo):
    with pytest.raises(Cancelled):
        Upscaler(force_cpu=True).upscale(photo, 4, cancelled=lambda: True)


@pytest.fixture(scope="session")
def portrait():
    path = os.path.join(os.path.dirname(__file__), "portrait.ppm")
    return cv2.imread(path)[..., ::-1].copy()


@pytest.mark.parametrize("size", [24, 110, 900])
def test_finds_faces_of_any_size(portrait, size):
    scale = size / 56                   # the face is 56 pixels tall
    h, w = portrait.shape[:2]
    image = cv2.resize(portrait, (round(w * scale), round(h * scale)), interpolation=cv2.INTER_AREA)
    faces = find_faces(image)
    assert len(faces) == 1
    x, y, fw, fh = (v / scale for v in faces[0])
    assert abs(x + fw / 2 - 112) < 8 and abs(y + fh / 2 - 60) < 8


def test_finds_no_faces_where_there_are_none(photo):
    assert find_faces(photo) == []


def test_natural_faces_are_the_real_pixels(portrait):
    faces = find_faces(portrait)
    up = Upscaler(force_cpu=True)
    plain = cv2.resize(portrait, None, fx=4, fy=4, interpolation=cv2.INTER_CUBIC).astype(int)
    ai = up.upscale(portrait, 4, faces=FaceKeeper(faces, 0))
    natural = up.upscale(portrait, 4, faces=FaceKeeper(faces, 1))
    x, y, w, h = (round(v * 4) for v in faces[0])
    face = np.s_[y:y + h, x:x + w]
    assert np.abs(natural[face] - plain[face]).mean() < 1.5
    assert np.abs(ai[face] - plain[face]).mean() > 2 * np.abs(natural[face] - plain[face]).mean()
    assert (ai[-200:] == natural[-200:]).all()      # the rest is untouched
    # Changing only the face setting gives the same result as starting over.
    assert (up.upscale(portrait, 4, faces=FaceKeeper(faces, 1), update=ai) == natural).all()


def test_finish_is_safe_on_extremes(photo):
    assert finish(photo, 0) is photo
    for value in (0, 4, 255):
        flat = np.full((60, 80, 3), value, np.uint8)
        assert abs(float(finish(flat, 1.8).mean()) - value) < 8
    assert finish(np.zeros((1, 1, 3), np.uint8), 1).shape == (1, 1, 3)
    assert finish(photo, 1, 4).shape == photo.shape


def test_finish_adds_no_local_contrast_to_kept_faces(portrait):
    faces = find_faces(portrait)
    x, y, w, h = (round(v) for v in faces[0])
    face = np.s_[y + h // 4:y + h * 3 // 4, x + w // 4:x + w * 3 // 4]
    edges = lambda image: cv2.Laplacian(image[face], cv2.CV_32F).std()
    plain = finish(portrait, 1.8, 2)
    kept = finish(portrait, 1.8, 2, FaceKeeper([tuple(v / 2 for v in faces[0])], 1))
    assert edges(kept) < 0.95 * edges(plain)
    assert (kept[-60:] == plain[-60:]).all()


def test_finish_has_no_strip_seams():
    flat = np.full((1100, 200, 3), 120, np.uint8)
    rows = finish(flat, 1.8).mean(axis=(1, 2))
    assert np.ptp(rows) < 1


def test_clock():
    assert clock(0) == "00:00.000"
    assert clock(59.9996) == "01:00.000"
    assert clock(3725.5) == "1:02:05.500"


def test_window_grabs_the_exact_frame_on_screen(clip, tmp_path):
    app = QApplication.instance() or QApplication([])
    w = MainWindow()
    w.show()

    def wait(condition, seconds=60):
        end = time.time() + seconds
        while not condition():
            assert time.time() < end, "timed out"
            app.processEvents()
            time.sleep(0.002)

    w.open_video(clip)
    wait(lambda: w._video_path and w.time_label.text().endswith("02.400"))
    w.toggle_play()
    wait(lambda: w._time > 0.5)
    shown = index(w.view._pixels)
    w.grab_photo()
    wait(lambda: w._original is not None)
    assert index(w._original) == shown
    assert not w._is_playing
    wait(lambda: w._result is not None)
    assert w._result.shape == (768, 1280, 3)

    w.look_box.setCurrentIndex(0)       # re-edits without upscaling again
    w._enhance()
    wait(lambda: w._result is not None)
    for name in ("é.png", "é.jpg"):
        assert w.write_photo(str(tmp_path / name))
        assert (tmp_path / name).stat().st_size > 1000
    w._saved = True
    w.back_to_video()
    w.step(1)
    wait(lambda: index(w.view._pixels) == shown + 1)
    w.step(-1)
    wait(lambda: index(w.view._pixels) == shown)
    w.close()
