"""Export the public SwingTrace model as the dynamic ONNX model used on Android."""
import argparse
from hashlib import file_digest
from pathlib import Path
from shutil import copyfile

from ultralytics import YOLO
import torch

SHA256 = "fcda5469a9cede0d4745d15dc797cd2ebcca4bda8b4e7e717b0b8c00a56d8744"

parser = argparse.ArgumentParser()
parser.add_argument("weights", type=Path)
parser.add_argument("output", type=Path)
args = parser.parse_args()
with args.weights.open("rb") as weights:
    if file_digest(weights, "sha256").hexdigest() != SHA256:
        raise ValueError("The weights do not match the published SwingTrace checkpoint.")
torch.set_num_threads(2)
model = YOLO(str(args.weights), task="detect")
assert list(model.names.values()) == ["0", "1", "3"]
exported = model.export(format="onnx", dynamic=True, imgsz=640, opset=17,
                        simplify=False, device="cpu", nms=False)
args.output.parent.mkdir(parents=True, exist_ok=True)
copyfile(exported, args.output)
