"""INT8 (QDQ) version of the SwingTrace model, in two steps.

1. Without ranges.json: write calibrate.onnx, the model with extra outputs that report the
   minimum and maximum of every tensor that will be quantized. Run it on real swing frames
   elsewhere and save the results as ranges.json ({tensor: [min, max]}). Only numbers are
   committed, never video frames.
2. With ranges.json: write swingtrace-int8.onnx using those ranges.
"""
import inspect
import json
import sys
from pathlib import Path

import numpy as np
import onnx
import onnxruntime
from onnxruntime.quantization import CalibrationMethod, QuantFormat, QuantType
from onnxruntime.quantization.calibrate import MinMaxCalibrater, TensorData, TensorsData
from onnxruntime.quantization.shape_inference import quant_pre_process

here = Path(__file__).parent
model = here.parents[1] / "app/src/main/assets/swingtrace.onnx"
out = Path(sys.argv[1] if len(sys.argv) > 1 else "out")
out.mkdir(parents=True, exist_ok=True)
print("onnxruntime", onnxruntime.__version__, "onnx", onnx.__version__)

prepared = out / "prepared.onnx"
quant_pre_process(str(model), str(prepared), skip_symbolic_shape=True)

# The detection head (box decoding, class scores) stays in float: its value ranges are wide
# and small errors there move the box centres directly.
graph = onnx.load(str(prepared)).graph
last_block = max(int(n.name.split("/")[1].split(".")[1]) for n in graph.node
                 if n.name.startswith("/model.") and n.name.split("/")[1].split(".")[1].isdigit())
head_prefix = f"/model.{last_block}/"
exclude = [n.name for n in graph.node if n.name.startswith(head_prefix) and n.op_type != "Conv"]
exclude += [n.name for n in graph.node if n.name.startswith(head_prefix + "dfl")]
print("head block", head_prefix, "float nodes", len(exclude))
(out / "nodes.txt").write_text("\n".join(f"{n.op_type}\t{n.name}" for n in graph.node))

ranges_file = here / "ranges.json"
if not ranges_file.exists():
    calibrator = MinMaxCalibrater(str(prepared), op_types_to_calibrate=None,
                                  augmented_model_path=str(out / "calibrate.onnx"))
    calibrator.augment_graph()
    names = [o.name for o in onnx.load(str(out / "calibrate.onnx")).graph.output]
    print("calibration outputs", len(names))
    (out / "exclude.json").write_text(json.dumps(exclude))
    sys.exit(0)

ranges = json.loads(ranges_file.read_text())
data = {name: TensorData(lowest=np.array(lo, dtype=np.float32), highest=np.array(hi, dtype=np.float32))
        for name, (lo, hi) in ranges.items()}
tensors = TensorsData(CalibrationMethod.MinMax, data)

from onnxruntime.quantization.qdq_quantizer import QDQQuantizer
print("QDQQuantizer", inspect.signature(QDQQuantizer.__init__))
quantizer = QDQQuantizer(
    onnx.load(str(prepared)),
    per_channel=True,
    reduce_range=False,
    weight_qType=QuantType.QInt8,
    activation_qType=QuantType.QUInt8,
    tensors_range=tensors,
    nodes_to_quantize=[],
    nodes_to_exclude=exclude,
    op_types_to_quantize=["Conv", "Mul", "Add", "Concat", "MaxPool", "Resize", "Sigmoid", "Split"],
    extra_options={"ActivationSymmetric": False, "WeightSymmetric": True},
)
quantizer.quantize_model()
quantizer.model.save_model_to_file(str(out / "swingtrace-int8.onnx"), False)
size = (out / "swingtrace-int8.onnx").stat().st_size
print("int8 model", size // 1_000_000, "MB")
