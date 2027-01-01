"""Write a short moving test video:  python tests/make_clip.py out.mp4"""
import sys

import av
import numpy as np

with av.open(sys.argv[1], "w") as out:
    stream = out.add_stream("mpeg4", rate=25)
    stream.codec_context.width, stream.codec_context.height = 320, 240
    stream.codec_context.pix_fmt = "yuv420p"
    y, x = np.mgrid[0:240, 0:320]
    for i in range(50):
        rgb = np.stack([(x + i * 3) % 256, y, (x ^ y) % 256], axis=2).astype(np.uint8)
        out.mux(stream.encode(av.VideoFrame.from_ndarray(rgb, "rgb24")))
    out.mux(stream.encode())
