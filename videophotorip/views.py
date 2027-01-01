"""The two picture areas: the video, and the before/after comparison."""
from __future__ import annotations

import cv2
import numpy as np
from PySide6.QtCore import QPointF, QRectF, Qt, Signal
from PySide6.QtGui import QColor, QFont, QImage, QPainter, QPen
from PySide6.QtWidgets import QSizePolicy, QWidget


def to_qimage(rgb: np.ndarray) -> QImage:
    """Wrap an RGB array without copying (QImage keeps the buffer alive)."""
    height, width = rgb.shape[:2]
    return QImage(rgb.data, width, height, 3 * width, QImage.Format.Format_RGB888)


class VideoView(QWidget):
    clicked = Signal()

    def __init__(self):
        super().__init__()
        self._image = None
        self._pixels = None
        self.setMinimumSize(480, 270)
        self.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Expanding)

    def show_image(self, rgb):
        self._pixels, self._image = rgb, to_qimage(rgb)
        self.update()

    def mousePressEvent(self, event):
        if event.button() == Qt.MouseButton.LeftButton:
            self.clicked.emit()

    def paintEvent(self, _):
        p = QPainter(self)
        p.fillRect(self.rect(), QColor("#0c0d10"))
        if self._image is None:
            p.setPen(QColor("#9aa0ab"))
            font = QFont(self.font())
            font.setPointSize(15)
            p.setFont(font)
            p.drawText(self.rect(), Qt.AlignmentFlag.AlignCenter,
                       "Drop a video here\nor click to choose one")
            return
        p.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
        size = self._image.size().scaled(self.size(), Qt.AspectRatioMode.KeepAspectRatio)
        p.drawImage(QRectF((self.width() - size.width()) / 2, (self.height() - size.height()) / 2,
                           size.width(), size.height()), self._image)


class CompareView(QWidget):
    """Original on the left of a draggable divider, enhanced on the right.

    Wheel zooms around the cursor, dragging moves the picture, double-click
    switches between the whole picture and a close-up.
    """

    def __init__(self):
        super().__init__()
        self._before = self._after = None
        self._split = 0.5
        self._zoom = 1.0                 # 1 fits the window
        self._center = QPointF(0.5, 0.5)  # picture point in the middle of the view
        self._cache = None
        self._drag = None
        self.setMinimumSize(480, 270)
        self.setMouseTracking(True)

    def set_before(self, rgb):
        self._before, self._after = rgb, None
        self._zoom, self._center, self._split = 1.0, QPointF(0.5, 0.5), 0.5
        self._changed()

    def set_after(self, rgb):
        self._after = rgb
        self._changed()

    def _changed(self):
        self._cache = None
        self.update()

    def resizeEvent(self, _):
        self._changed()

    def _picture_rect(self) -> QRectF:
        """Where the whole picture lies, in widget coordinates."""
        h, w = self._before.shape[:2]
        fit = min(self.width() / w, self.height() / h) * self._zoom
        rw, rh = w * fit, h * fit

        def place(extent, view, c):
            if extent <= view:
                return (view - extent) / 2, 0.5
            pos = min(0.0, max(view - extent, view / 2 - c * extent))
            return pos, (view / 2 - pos) / extent

        x, cx = place(rw, self.width(), self._center.x())
        y, cy = place(rh, self.height(), self._center.y())
        self._center = QPointF(cx, cy)
        return QRectF(x, y, rw, rh)

    def _crop(self, rgb, rect, visible):
        """The visible part, resampled to screen pixels (kept until the view moves)."""
        ratio = self.devicePixelRatioF()
        h, w = rgb.shape[:2]
        sx, sy = w / rect.width(), h / rect.height()
        # Widen to whole source pixels, so that both sides stay aligned.
        x0, y0 = int((visible.x() - rect.x()) * sx), int((visible.y() - rect.y()) * sy)
        x1 = min(w, int(np.ceil((visible.right() - rect.x()) * sx)))
        y1 = min(h, int(np.ceil((visible.bottom() - rect.y()) * sy)))
        target = QRectF(rect.x() + x0 / sx, rect.y() + y0 / sy, (x1 - x0) / sx, (y1 - y0) / sy)
        size = (max(1, round(target.width() * ratio)), max(1, round(target.height() * ratio)))
        shrinking = size[0] < x1 - x0
        pixels = cv2.resize(rgb[y0:y1, x0:x1], size,
                            interpolation=cv2.INTER_AREA if shrinking else cv2.INTER_CUBIC)
        return target, to_qimage(pixels), pixels

    def paintEvent(self, _):
        p = QPainter(self)
        p.fillRect(self.rect(), QColor("#0c0d10"))
        if self._before is None:
            return
        rect = self._picture_rect()
        visible = rect.intersected(QRectF(self.rect()))
        if self._cache is None:
            self._cache = [None if image is None else self._crop(image, rect, visible)
                           for image in (self._before, self._after)]
        before, after = self._cache
        p.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)
        p.setClipRect(visible)
        p.drawImage(before[0], before[1])
        if after is None:
            return
        x = self._split * self.width()
        p.setClipRect(visible.intersected(QRectF(x, 0, self.width() - x, self.height())))
        p.drawImage(after[0], after[1])
        p.setClipping(False)
        p.setRenderHint(QPainter.RenderHint.Antialiasing)
        p.setPen(QPen(QColor(255, 255, 255, 220), 2))
        p.drawLine(QPointF(x, 0), QPointF(x, self.height()))
        p.setBrush(QColor("#ffffff"))
        p.drawEllipse(QPointF(x, self.height() / 2), 13, 13)
        p.setPen(QPen(QColor("#22252c"), 2))
        mid = self.height() / 2
        for side in (-1, 1):
            p.drawLine(QPointF(x + side * 3, mid - 4), QPointF(x + side * 7, mid))
            p.drawLine(QPointF(x + side * 3, mid + 4), QPointF(x + side * 7, mid))
        for text, left in (("Original", 14), ("Enhanced", self.width() - 94)):
            box = QRectF(left, 14, 80, 24)
            p.setPen(Qt.PenStyle.NoPen)
            p.setBrush(QColor(0, 0, 0, 160))
            p.drawRoundedRect(box, 6, 6)
            p.setPen(QColor("#ffffff"))
            p.drawText(box, Qt.AlignmentFlag.AlignCenter, text)

    def _near_split(self, pos):
        return self._after is not None and abs(pos.x() - self._split * self.width()) < 14

    def mousePressEvent(self, event):
        if event.button() == Qt.MouseButton.LeftButton and self._before is not None:
            pos = event.position()
            self._drag = "split" if self._near_split(pos) else pos

    def mouseMoveEvent(self, event):
        pos = event.position()
        if self._drag == "split":
            self._split = min(1.0, max(0.0, pos.x() / max(1, self.width())))
            self.update()
        elif self._drag is not None:
            rect, moved = self._picture_rect(), pos - self._drag
            self._center -= QPointF(moved.x() / rect.width(), moved.y() / rect.height())
            self._drag = pos
            self._changed()
        else:
            shape = (Qt.CursorShape.SplitHCursor if self._near_split(pos)
                     else Qt.CursorShape.OpenHandCursor)
            self.setCursor(shape)

    def mouseReleaseEvent(self, _):
        self._drag = None

    def mouseDoubleClickEvent(self, event):
        if self._before is not None:
            self._zoom_to(1.0 if self._zoom > 1 else 4.0, event.position())

    def wheelEvent(self, event):
        if self._before is not None:
            self._zoom_to(self._zoom * 1.0015 ** event.angleDelta().y(), event.position())

    def _zoom_to(self, zoom, pos):
        rect = self._picture_rect()
        u, v = (pos.x() - rect.x()) / rect.width(), (pos.y() - rect.y()) / rect.height()
        zoom = min(16.0, max(1.0, zoom))
        grow = zoom / self._zoom
        self._zoom = zoom
        self._center = QPointF(u + (self.width() / 2 - pos.x()) / (rect.width() * grow),
                               v + (self.height() / 2 - pos.y()) / (rect.height() * grow))
        self._changed()
