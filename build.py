"""Build the app into dist/:  pip install pyinstaller && python build.py"""
import os

import PyInstaller.__main__

PyInstaller.__main__.run([
    "app.py", "--name", "VideoPhotoRip", "--onefile", "--windowed", "--noconfirm",
    "--add-data", f"videophotorip/models{os.pathsep}videophotorip/models",
    "--collect-binaries", "onnxruntime",
])
