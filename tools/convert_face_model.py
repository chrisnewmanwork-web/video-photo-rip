"""Let the YuNet face detector accept pictures of any size.

    python tools/convert_face_model.py yunet_n_640_640.onnx videophotorip/models/yunet.onnx

Source: https://github.com/ShiqiYu/libfacedetection.train (BSD 3-Clause)
"""
import sys

import onnx

model = onnx.load(sys.argv[1])
shape = model.graph.input[0].type.tensor_type.shape
shape.dim[2].dim_param, shape.dim[3].dim_param = "h", "w"
for output in model.graph.output:
    output.type.tensor_type.shape.dim[1].dim_param = "n" + output.name
del model.graph.value_info[:]
onnx.checker.check_model(model)
onnx.save(model, sys.argv[2])
