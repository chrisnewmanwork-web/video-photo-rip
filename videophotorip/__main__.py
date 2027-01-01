import sys


def self_test(path):
    """Used by the build to prove that the packaged app works: grab, enhance, save."""
    from PySide6.QtCore import QTimer
    from PySide6.QtWidgets import QApplication
    from videophotorip.window import MainWindow

    app = QApplication([])
    window = MainWindow()
    window.show()
    result = {"code": 1}

    def finished(*_):
        ok = window.write_photo(path + ".png") and window.write_photo(path + ".jpg")
        result["code"] = 0 if ok else 2
        window._saved = True            # otherwise quitting asks about saving
        app.quit()

    # Runs after the window's own handlers, so the result is in place.
    window.enhancer.done.connect(finished)
    window.player.opened.connect(lambda _: window.grab_photo())
    window.open_video(path)
    QTimer.singleShot(180_000, app.quit)
    app.exec()
    window.close()
    return result["code"]


def main():
    if len(sys.argv) == 3 and sys.argv[1] == "--self-test":
        return self_test(sys.argv[2])
    from PySide6.QtWidgets import QApplication
    from videophotorip import APP_NAME
    from videophotorip.window import MainWindow

    app = QApplication(sys.argv)
    app.setApplicationName(APP_NAME)
    app.setStyle("Fusion")
    window = MainWindow()
    window.show()
    if len(sys.argv) > 1:               # "Open with", or a file dropped on the icon
        window.open_video(sys.argv[1])
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
