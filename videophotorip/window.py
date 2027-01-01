"""The application window."""
from __future__ import annotations

import threading
from pathlib import Path

from PySide6.QtCore import QObject, QStandardPaths, Qt, Signal
from PySide6.QtGui import QColorSpace, QKeySequence, QShortcut
from PySide6.QtWidgets import (QComboBox, QFileDialog, QHBoxLayout, QLabel, QMainWindow,
                               QMessageBox, QProgressBar, QPushButton, QSlider, QStackedWidget,
                               QStyle, QStyleOptionSlider, QVBoxLayout, QWidget)

from . import APP_NAME
from .enhance import (Cancelled, FaceKeeper, Upscaler, choose_scale,
                      find_faces, finish)
from .player import Player
from .views import CompareView, VideoView, to_qimage

VIDEO_TYPES = ("*.mp4 *.mov *.m4v *.mkv *.avi *.webm *.wmv *.mpg *.mpeg "
               "*.mts *.m2ts *.ts *.3gp *.flv *.ogv")

STYLE = """
QWidget { background: #16181d; color: #e8eaee; font-size: 10pt; }
QPushButton { background: #2a2e37; border: 1px solid #2a2e37; border-radius: 7px; padding: 8px 14px; }
QPushButton:hover { background: #363b47; }
QPushButton:focus, QComboBox:focus { border-color: #7fb0ff; }
QPushButton:disabled { color: #767c88; background: #1f2229; }
QPushButton#primary { background: #2f6fde; font-weight: 600; }
QPushButton#primary:hover { background: #437fe8; }
QPushButton#primary:disabled { background: #25406f; color: #93a3bf; }
QComboBox { background: #2a2e37; border: 1px solid #2a2e37; border-radius: 7px; padding: 7px 10px; }
QComboBox QAbstractItemView { background: #2a2e37; selection-background-color: #2f6fde; }
QSlider { min-height: 22px; }
QSlider::groove:horizontal { height: 6px; background: #2f333d; border-radius: 3px; }
QSlider::sub-page:horizontal { background: #2f6fde; border-radius: 3px; }
QSlider::sub-page:horizontal:disabled { background: #2f333d; }
QSlider::handle:horizontal { width: 16px; margin: -5px 0; border-radius: 8px; background: #ffffff; }
QSlider::handle:horizontal:disabled { background: #767c88; }
QProgressBar { background: #2f333d; border: none; border-radius: 3px; max-height: 6px; }
QProgressBar::chunk { background: #2f6fde; border-radius: 3px; }
QLabel#muted { color: #9aa0ab; }
"""


def clock(t: float) -> str:
    ms = round(max(t, 0) * 1000)
    hours, minutes = ms // 3_600_000, ms // 60_000 % 60
    text = f"{minutes:02}:{ms // 1000 % 60:02}.{ms % 1000:03}"
    return f"{hours}:{text}" if hours else text


class SeekSlider(QSlider):
    """A slider that jumps to wherever it is clicked."""

    def __init__(self):
        super().__init__(Qt.Orientation.Horizontal)
        self.setFocusPolicy(Qt.FocusPolicy.NoFocus)  # arrow keys step frames

    def mousePressEvent(self, event):
        option = QStyleOptionSlider()
        self.initStyleOption(option)
        handle = self.style().subControlRect(QStyle.ComplexControl.CC_Slider, option,
                                             QStyle.SubControl.SC_SliderHandle, self)
        if event.button() == Qt.MouseButton.LeftButton and not handle.contains(event.position().toPoint()):
            span = max(1, self.width() - handle.width())
            x = round(event.position().x() - handle.width() / 2)
            value = QStyle.sliderValueFromPosition(self.minimum(), self.maximum(), x, span)
            self.setValue(value)
            self.sliderMoved.emit(value)
        super().mousePressEvent(event)


class Enhancer(QObject):
    """Runs enhancement in the background. Only the newest request reports back."""
    progress = Signal(int, float)
    done = Signal(int, object, int)     # job, photo, number of faces
    failed = Signal(int, str)

    def __init__(self):
        super().__init__()
        self._job = 0
        self._lock = threading.Lock()   # one job at a time; old ones stop early
        self._upscaler = None
        self._cached = (None, 0, None)  # source, scale, upscaled
        self._faces = []                # in the cached source
        self._face_strength = None      # used for the cached result; None if part done

    def cancel(self):
        self._job += 1

    def shutdown(self):
        self.cancel()
        self._lock.acquire(timeout=8)   # let a running job notice and stop

    def is_current(self, job):
        return job == self._job

    def start(self, image, scale, strength, face_strength):
        self._job += 1
        threading.Thread(target=self._run, args=(self._job, image, scale, strength, face_strength),
                         daemon=True).start()

    def _run(self, job, image, scale, strength, face_strength):
        with self._lock:
            try:
                if not self.is_current(job):
                    return
                source, cached_scale, big = self._cached
                fresh = source is not image or cached_scale != scale
                if fresh or self._face_strength != face_strength:
                    if fresh:
                        self._cached, big = (None, 0, None), None
                        self._faces = find_faces(image)
                    self._face_strength = None
                    self._upscaler = self._upscaler or Upscaler()
                    big = self._upscaler.upscale(
                        image, scale, lambda f: self.progress.emit(job, f),
                        lambda: not self.is_current(job),
                        FaceKeeper(self._faces, face_strength), big)
                    self._cached = (image, scale, big)
                    self._face_strength = face_strength
                photo = finish(big, strength, scale, FaceKeeper(self._faces, face_strength))
                # The cached picture may be updated later, so never hand it out.
                self.done.emit(job, big.copy() if photo is big else photo, len(self._faces))
            except Cancelled:
                pass
            except MemoryError:
                self.failed.emit(job, "There isn't enough memory for a photo this large. "
                                      "Try the 2× size.")
            except Exception as e:
                self.failed.emit(job, f"The photo couldn't be enhanced.\n\n{e}")


class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle(APP_NAME)
        self.setStyleSheet(STYLE)
        self.setAcceptDrops(True)
        self.resize(1120, 760)
        self._video_path: Path | None = None
        self._requested_path: Path | None = None
        self._time = 0.0
        self._is_playing = False
        self._original = self._result = None
        self._photo_time = 0.0
        self._saved = True

        self.player = Player()
        self.enhancer = Enhancer()
        self.pages = QStackedWidget()
        self.pages.addWidget(self._build_player_page())
        self.pages.addWidget(self._build_photo_page())
        self.setCentralWidget(self.pages)

        self.player.opened.connect(self._on_opened)
        self.player.frame.connect(self._on_frame)
        self.player.playing.connect(self._on_playing)
        self.player.sharpest.connect(self._on_sharpest)
        self.player.grabbed.connect(self._on_grabbed)
        self.player.failed.connect(self._on_player_failed)
        self.enhancer.progress.connect(self._on_progress)
        self.enhancer.done.connect(self._on_enhanced)
        self.enhancer.failed.connect(self._on_enhance_failed)

        QShortcut(QKeySequence.StandardKey.Open, self, self.choose_video)
        QShortcut(QKeySequence.StandardKey.Save, self, self._save_shortcut)
        for key, action in ((Qt.Key.Key_Space, self.toggle_play),
                            (Qt.Key.Key_Left, lambda: self.step(-1)),
                            (Qt.Key.Key_Right, lambda: self.step(1)),
                            (Qt.Key.Key_Return, self.grab_photo)):
            QShortcut(QKeySequence(key), self.pages.widget(0), action,
                      context=Qt.ShortcutContext.WidgetWithChildrenShortcut)
        QShortcut(QKeySequence(Qt.Key.Key_Escape), self.pages.widget(1), self.back_to_video,
                  context=Qt.ShortcutContext.WidgetWithChildrenShortcut)
        self._enable_controls(False)

    # --- layout -----------------------------------------------------------

    @staticmethod
    def _button(text, action, tip="", primary=False):
        button = QPushButton(text)
        button.clicked.connect(lambda: action())
        button.setToolTip(tip)
        if primary:
            button.setObjectName("primary")
        return button

    def _build_player_page(self):
        self.view = VideoView()
        self.view.clicked.connect(lambda: self.toggle_play() if self._video_path
                                  else self.choose_video())
        self.slider = SeekSlider()
        self.slider.sliderMoved.connect(lambda ms: self.player.send("seek", ms / 1000))
        self.time_label = QLabel("00:00.000 / 00:00.000")
        self.hint = QLabel("")
        self.hint.setObjectName("muted")
        self.play_button = self._button("Play", self.toggle_play, "Space")
        self.play_button.setMinimumWidth(80)
        self.controls = [
            self.play_button,
            self._button("◀ Frame", lambda: self.step(-1), "Back one frame (Left arrow)"),
            self._button("Frame ▶", lambda: self.step(1), "Forward one frame (Right arrow)"),
            self._button("Find sharpest", self.find_sharpest,
                         "Jump to the least blurry frame within half a second"),
            self._button("Grab photo", self.grab_photo, "Enhance this frame (Enter)", primary=True),
        ]
        for button in self.controls:    # keep Space and the arrows for the video
            button.setFocusPolicy(Qt.FocusPolicy.NoFocus)
        open_button = self._button("Open video…", self.choose_video, "Ctrl+O")
        open_button.setFocusPolicy(Qt.FocusPolicy.NoFocus)

        seek_row = QHBoxLayout()
        seek_row.addWidget(self.slider, 1)
        seek_row.addWidget(self.time_label)
        row = QHBoxLayout()
        row.addWidget(open_button)
        row.addSpacing(12)
        for button in self.controls[:-1]:
            row.addWidget(button)
        row.addWidget(self.hint, 1)
        row.addWidget(self.controls[-1])
        page = QWidget()
        page.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        layout = QVBoxLayout(page)
        layout.addWidget(self.view, 1)
        layout.addLayout(seek_row)
        layout.addLayout(row)
        return page

    def _build_photo_page(self):
        self.compare = CompareView()
        self.progress = QProgressBar()
        self.progress.setTextVisible(False)
        self.progress.setRange(0, 1000)
        self.status = QLabel("")
        self.status.setObjectName("muted")
        self.size_box = QComboBox()
        self.size_box.addItem("2× size", 2)
        self.size_box.addItem("4× size", 4)
        self.look_box = QComboBox()
        for name, strength in (("No colour edit", 0.0), ("Natural", 1.0), ("Vivid", 1.8)):
            self.look_box.addItem(name, strength)
        self.look_box.setCurrentIndex(1)
        self.face_box = QComboBox()
        for name, strength in (("Natural", 1.0), ("Balanced", 0.5), ("Full AI", 0.0)):
            self.face_box.addItem(name, strength)
        self.face_box.setToolTip("Natural keeps people's real faces. Full AI redraws them, "
                                 "which is sharper but can change how they look.")
        self.face_box.activated.connect(lambda _: self._enhance())
        self.size_box.activated.connect(lambda _: self._enhance())
        self.look_box.activated.connect(lambda _: self._enhance())
        self.save_button = self._button("Save photo…", self.save, "Ctrl+S", primary=True)

        row = QHBoxLayout()
        row.addWidget(self._button("◀ Back to video", self.back_to_video, "Esc"))
        row.addSpacing(12)
        row.addWidget(QLabel("Size"))
        row.addWidget(self.size_box)
        row.addWidget(QLabel("Faces"))
        row.addWidget(self.face_box)
        row.addWidget(QLabel("Look"))
        row.addWidget(self.look_box)
        row.addSpacing(8)
        row.addWidget(self.status, 1)
        row.addWidget(self.save_button)
        page = QWidget()
        layout = QVBoxLayout(page)
        layout.addWidget(self.compare, 1)
        layout.addWidget(self.progress)
        layout.addLayout(row)
        return page

    def _enable_controls(self, on):
        for widget in (*self.controls, self.slider):
            widget.setEnabled(on)

    # --- video page -------------------------------------------------------

    def choose_video(self):
        start = str(self._video_path.parent) if self._video_path else \
            QStandardPaths.writableLocation(QStandardPaths.StandardLocation.MoviesLocation)
        path, _ = QFileDialog.getOpenFileName(self, "Open video", start,
                                              f"Videos ({VIDEO_TYPES});;All files (*)")
        if path:
            self.open_video(path)

    def open_video(self, path):
        if not self.back_to_video():
            return
        self._requested_path = Path(path)
        self.hint.setText("Opening…")
        self.player.send("open", str(path))

    def dragEnterEvent(self, event):
        if any(url.isLocalFile() for url in event.mimeData().urls()):
            event.acceptProposedAction()

    def dropEvent(self, event):
        for url in event.mimeData().urls():
            if url.isLocalFile():
                self.open_video(url.toLocalFile())
                break

    def toggle_play(self):
        if self._video_path:
            if self._is_playing:
                self.player.send("pause", self._time)
            else:
                self.player.send("play")

    def step(self, direction):
        if self._video_path:
            self.player.send("step", direction, self._time)

    def find_sharpest(self):
        if self._video_path:
            self.hint.setText("Looking…")
            self.player.send("sharpest", self._time)

    def grab_photo(self):
        if self._video_path and self.pages.currentIndex() == 0:
            self.player.send("grab", self._time)

    def _on_opened(self, duration):
        self._video_path = self._requested_path
        self.setWindowTitle(f"{self._video_path.name} – {APP_NAME}")
        self._duration = duration
        self.slider.setRange(0, max(1, round(duration * 1000)))
        self.slider.setPageStep(1000)
        self._enable_controls(True)

    def _on_frame(self, rgb, t):
        self._time = t
        self.view.show_image(rgb)
        if not self.slider.isSliderDown():
            self.slider.setValue(round(t * 1000))
        self.time_label.setText(f"{clock(t)} / {clock(self._duration)}")
        self.hint.setText("")
        self.player.frame_shown()

    def _on_playing(self, playing):
        self._is_playing = playing
        self.play_button.setText("Pause" if playing else "Play")

    def _on_sharpest(self, found):
        self.hint.setText("Moved to a sharper frame" if found
                          else "This is already the sharpest nearby")

    def _on_player_failed(self, message):
        self.hint.setText("")
        QMessageBox.warning(self, APP_NAME, message)

    # --- photo page -------------------------------------------------------

    def _on_grabbed(self, rgb, t):
        if self.pages.currentIndex() == 1:
            return                      # Enter was pressed twice
        self._original, self._photo_time = rgb, t
        self.size_box.setCurrentIndex(self.size_box.findData(choose_scale(rgb)))
        self.compare.set_before(rgb)
        self.pages.setCurrentIndex(1)
        self._enhance()

    def _enhance(self):
        self._result = None
        self.save_button.setEnabled(False)
        self.progress.setValue(0)
        self.progress.show()
        self.status.setText("Enhancing…")
        self.enhancer.start(self._original, self.size_box.currentData(),
                            self.look_box.currentData(), self.face_box.currentData())

    def _on_progress(self, job, fraction):
        if self.enhancer.is_current(job):
            self.progress.setValue(round(fraction * 1000))
            self.status.setText(f"Enhancing… {fraction:.0%}" if fraction < 1 else "Finishing…")

    def _on_enhanced(self, job, rgb, faces):
        if not self.enhancer.is_current(job):
            return
        self._result, self._saved = rgb, False
        self.compare.set_after(rgb)
        self.progress.hide()
        h, w = rgb.shape[:2]
        old_h, old_w = self._original.shape[:2]
        found = f"  ·  {faces} face{'s' * (faces != 1)} found" if faces else ""
        self.status.setText(f"{old_w} × {old_h}  →  {w} × {h}{found}")
        self.save_button.setEnabled(True)
        self.save_button.setFocus()

    def _on_enhance_failed(self, job, message):
        if self.enhancer.is_current(job):
            self.progress.hide()
            self.status.setText("Not enhanced")
            QMessageBox.warning(self, APP_NAME, message)

    def _save_shortcut(self):
        if self.pages.currentIndex() == 1 and self._result is not None:
            self.save()

    def save(self):
        folder = QStandardPaths.writableLocation(QStandardPaths.StandardLocation.PicturesLocation)
        folder = getattr(self, "_save_folder", folder)
        stamp = clock(self._photo_time).replace(":", "-")
        suggested = Path(folder) / f"{self._video_path.stem} {stamp}.jpg"
        path, chosen = QFileDialog.getSaveFileName(
            self, "Save photo", str(suggested), "JPEG photo (*.jpg);;PNG, no compression loss (*.png)")
        if not path:
            return
        if Path(path).suffix.lower() not in (".jpg", ".jpeg", ".png"):
            path += ".png" if "png" in chosen else ".jpg"
        elif "png" in chosen and path == str(suggested):
            path = str(suggested.with_suffix(".png"))
        if self.write_photo(path):
            self._saved = True
            self._save_folder = str(Path(path).parent)
            self.status.setText(f"Saved to {path}")
        else:
            QMessageBox.warning(self, APP_NAME, f"The photo couldn't be saved to\n{path}")

    def write_photo(self, path) -> bool:
        image = to_qimage(self._result)
        image.setColorSpace(QColorSpace(QColorSpace.NamedColorSpace.SRgb))
        image.setDotsPerMeterX(11811)   # 300 dpi, the usual for print
        image.setDotsPerMeterY(11811)
        return image.save(str(path), quality=-1 if path.lower().endswith(".png") else 96)

    def _may_discard(self):
        if self.pages.currentIndex() == 0 or self._result is None or self._saved:
            return True
        answer = QMessageBox.question(self, APP_NAME, "Leave without saving this photo?",
                                      QMessageBox.StandardButton.Discard |
                                      QMessageBox.StandardButton.Cancel)
        return answer == QMessageBox.StandardButton.Discard

    def back_to_video(self) -> bool:
        if not self._may_discard():
            return False
        self.enhancer.cancel()
        self._original = self._result = None
        self.pages.setCurrentIndex(0)
        self.pages.widget(0).setFocus()
        return True

    def closeEvent(self, event):
        if not self._may_discard():
            event.ignore()
            return
        self.hide()
        self.enhancer.shutdown()
        self.player.shutdown()
        event.accept()
