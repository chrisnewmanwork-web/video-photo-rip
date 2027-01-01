"""Rebuild videophotorip/models/realesr-general-x4v3.onnx from the official weights.

Only needed if you want to change the model. No PyTorch required:

    pip install onnx numpy
    python tools/convert_model.py general.pth wdn.pth out.onnx

Weights: https://github.com/xinntao/Real-ESRGAN/releases/tag/v0.2.5.0
"general" removes a lot of noise (and some texture); "wdn" keeps more of both.
They are designed to be blended, and DENOISE is the share given to "general".
"""
import collections
import pickle
import sys
import zipfile

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

DENOISE = 0.5


def load_pth(path):
    """Read a PyTorch state dict, allowing only the few types it needs."""
    archive = zipfile.ZipFile(path)
    root = archive.namelist()[0].split("/")[0]

    def rebuild(storage, offset, size, stride, *_):
        assert offset == 0
        expected = [int(np.prod(size[i + 1:])) for i in range(len(size))]
        assert list(stride) == expected, "non-contiguous tensor"
        return storage[: int(np.prod(size))].reshape(size)

    class Unpickler(pickle.Unpickler):
        def find_class(self, module, name):
            allowed = {
                ("torch._utils", "_rebuild_tensor_v2"): rebuild,
                ("torch", "FloatStorage"): np.float32,
                ("collections", "OrderedDict"): collections.OrderedDict,
            }
            return allowed[(module, name)]

        def persistent_load(self, pid):
            _, dtype, key, _, _ = pid
            return np.frombuffer(archive.read(f"{root}/data/{key}"), dtype)

    with archive.open(f"{root}/data.pkl") as f:
        return Unpickler(f).load()["params"]


def build(weights):
    """SRVGGNetCompact: conv/PReLU chain, pixel shuffle, plus nearest upsample."""
    nodes, tensors = [], []

    def const(name, value):
        tensors.append(numpy_helper.from_array(np.ascontiguousarray(value), name))
        return name

    indices = sorted({int(k.split(".")[1]) for k in weights})
    x = "input"
    for i in indices:
        w = weights[f"body.{i}.weight"]
        out = f"x{i}"
        if w.ndim == 4:
            inputs = [x, const(f"w{i}", w), const(f"b{i}", weights[f"body.{i}.bias"])]
            nodes.append(helper.make_node("Conv", inputs, [out], pads=[1] * 4))
        else:
            slope = const(f"s{i}", w.reshape(-1, 1, 1))
            nodes.append(helper.make_node("PRelu", [x, slope], [out]))
        x = out
    nodes.append(helper.make_node("DepthToSpace", [x], ["detail"], blocksize=4, mode="CRD"))
    # Nearest-neighbour base image, written as tile + shuffle so that every
    # execution provider (including DirectML) agrees on the pixel grid.
    nodes.append(helper.make_node("Gather", ["input", const("idx", np.repeat(np.arange(3), 16))],
                                  ["tiled"], axis=1))
    nodes.append(helper.make_node("DepthToSpace", ["tiled"], ["base"], blocksize=4, mode="CRD"))
    nodes.append(helper.make_node("Add", ["detail", "base"], ["output"]))

    def io(name, h, w):
        return helper.make_tensor_value_info(name, TensorProto.FLOAT, [1, 3, h, w])

    graph = helper.make_graph(nodes, "realesr-general-x4v3", [io("input", "h", "w")],
                              [io("output", "H", "W")], tensors)
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)], ir_version=8)
    onnx.checker.check_model(model)
    return model


if __name__ == "__main__":
    general, wdn = load_pth(sys.argv[1]), load_pth(sys.argv[2])
    mixed = {k: (DENOISE * general[k] + (1 - DENOISE) * wdn[k]).astype(np.float32)
             for k in general}
    onnx.save(build(mixed), sys.argv[3])
