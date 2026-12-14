"""Fine-tune the Quest glyph CNN on last-move highlighting. Requires numpy, Pillow, torch, onnx."""
import argparse
import csv
import re
from collections import Counter
from copy import deepcopy
from pathlib import Path

import numpy as np
import onnx
from onnx import numpy_helper
from PIL import Image, ImageDraw
import torch
from torch import nn
from torch.nn import functional as F

SIZE = 32
KINDS = ("K", "R", "B", "G", "S", "N", "L", "P", "+R", "+B", "+S", "+N", "+L", "+P")
OFFICIAL_BOARD = (13, 430, 1068, 1582)


def load(path):
    graph = onnx.load(path)
    params = {p.name: numpy_helper.to_array(p).copy() for p in graph.graph.initializer}
    layers = []
    weights = {}
    for node in graph.graph.node:
        a = {i.name: onnx.helper.get_attribute_value(i) for i in node.attribute}
        if node.op_type in ("Conv", "Gemm"):
            wn, bn = node.input[1:]
            w = params[wn]
            if node.op_type == "Conv":
                q = nn.Conv2d(w.shape[1], w.shape[0], w.shape[2:], stride=a["strides"], padding=a["pads"][:2])
            else:
                assert a["transB"] == 1
                q = nn.Linear(w.shape[1], w.shape[0])
            with torch.no_grad():
                q.weight.copy_(torch.from_numpy(w))
                q.bias.copy_(torch.from_numpy(params[bn]))
            weights[wn], weights[bn] = q.weight, q.bias
        elif node.op_type == "Relu":
            q = nn.ReLU()
        elif node.op_type == "MaxPool":
            q = nn.MaxPool2d(a["kernel_shape"], a["strides"])
        elif node.op_type == "Flatten":
            q = nn.Flatten()
        else:
            raise ValueError(node.op_type)
        layers.append(q)
    return nn.Sequential(*layers).to(memory_format=torch.channels_last), graph, weights


def board_tokens(sfen):
    cells = []
    for x in re.findall(r"\+?[a-zA-Z]|[1-9]", sfen.split()[0]):
        cells.extend([None] * int(x) if x.isdigit() else [x])
    assert len(cells) == 81
    return cells


def extract(im, frame, cell, flip, shift=(0, 0)):
    l, t, r, b = frame
    w, h = (r-l)/9, (b-t)/9
    x, y = cell % 9, cell // 9
    dx, dy = shift
    box = (round(l+(x+.08)*w)+dx, round(t+(y+.08)*h)+dy,
           round(l+(x+.92)*w)+dx, round(t+(y+.92)*h)+dy)
    tile = im.crop(box).resize((SIZE, SIZE), Image.Resampling.BILINEAR)
    return np.asarray(tile.transpose(Image.Transpose.ROTATE_180) if flip else tile)


def red_background(x):
    return (float(np.mean(x[[1, 6, 14], 0, 0].astype(float)-x[[1, 6, 14], 0, 1])) > 95 and
            float(np.mean(x[[1, 6, 14], -1, 0].astype(float)-x[[1, 6, 14], -1, 1])) > 95)


def samples(args, rng):
    x, y, red = [], [], []
    def add(tile, kind):
        x.append(tile); y.append(kind); red.append(red_background(tile))
    with (args.dataset/"train.csv").open(encoding="utf-8-sig", newline="") as f:
        for row in csv.DictReader(f):
            if row["game_id"] != "game-01":
                continue
            with Image.open(args.dataset/row["image"]) as source:
                im = source.convert("RGB")
            for cell, token in enumerate(board_tokens(row["sfen"])):
                if not token:
                    continue
                kind = KINDS.index(token.upper())
                flip = token.islower()
                tile = extract(im, OFFICIAL_BOARD, cell, flip)
                add(tile, kind)
                if token.startswith("+"):
                    for _ in range(3):
                        add(extract(im, OFFICIAL_BOARD, cell, flip, tuple(rng.integers(-4, 5, 2))), kind)
    if args.extra:
        # Only the labeled tile is used. Remove the recognizer's own diagnostic
        # badge at the frame edge, rather than training on its incorrect text.
        with Image.open(args.extra) as source:
            im = source.convert("RGB")
        for dx, dy in ((0,0),(-3,0),(3,0),(0,-3),(0,3)):
            tile = extract(im, (10,366,913,1348), 79, True, (dx,dy)).copy()
            # After rotation the app's label occupies the upper-right. The
            # canonical glyph is in the center and stays intact.
            tile[:6, 12:] = tile[6:7, 12:]
            x.append(tile); y.append(KINDS.index("+L")); red.append(True)
    return np.asarray(x), np.asarray(y), np.asarray(red)


def features(x):
    r, g, b = x.unbind(1)
    return torch.stack((((.46-(.30*r+.59*g+.11*b))*3.2).clamp(0,1),
                        (2.3*(r-g-.18)).clamp(0,1)), 1).contiguous(memory_format=torch.channels_last)


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--dataset", type=Path, required=True)
    p.add_argument("--model", type=Path, required=True)
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("--extra", type=Path, help="Labeled Quest position: 2i, upside-down promoted lance")
    p.add_argument("--epochs", type=int, default=4)
    args = p.parse_args()
    rng = np.random.default_rng(6597)
    torch.manual_seed(6597)
    torch.set_num_threads(5)
    torch.set_num_interop_threads(1)
    x,y,red=samples(args,rng)
    n_extra = 5 if args.extra else 0
    count = np.bincount(y, minlength=14)
    print("Train tiles",len(y),"classes",count.tolist(),"natural red",Counter(y[red].tolist()),"additional real",n_extra,flush=True)
    x=torch.from_numpy(x).permute(0,3,1,2)
    labels=torch.from_numpy(y)
    model,graph,weights=load(args.model)
    teacher=deepcopy(model).eval()
    opt=torch.optim.AdamW([
        {"params":list(model.parameters())[:-2], "lr":.00010},
        {"params":list(model.parameters())[-2:], "lr":.00022}
    ],weight_decay=.0001)
    mask=Image.new("L",(32,32),0)
    ImageDraw.Draw(mask).polygon([(16,0),(27,4),(31,31),(0,31),(4,4)],fill=255)
    bg=torch.from_numpy(1-np.array(mask,dtype=np.float32)/255)[None,None]
    weights_sample=(np.maximum(count[y],6)**-.62)*np.where(red,2.4,1.0)
    if n_extra:
        weights_sample[-n_extra:]*=4
    weights_sample/=weights_sample.sum()
    new_batch=96
    for ep in range(args.epochs):
        losses=[]
        for sel in np.array_split(rng.choice(len(y),new_batch*48,p=weights_sample),48):
            base=x[sel].float()/255
            target=labels[sel]
            aug=base.clone()
            flag=torch.from_numpy((rng.random(len(sel)) < .65)&(~red[sel]))
            if flag.any():
                a=torch.rand((int(flag.sum()),1,1,1))*.23+.34
                tone=torch.tensor([.98,.25,.20])[None,:,None,None]
                aug[flag]=aug[flag]*(1-bg*a)+tone*bg*a
            angle=torch.zeros((len(sel),2,3))
            angle[:,0,0]=1+torch.rand(len(sel))*.10-.05
            angle[:,1,1]=1+torch.rand(len(sel))*.10-.05
            angle[:,:,2]=torch.rand((len(sel),2))*.12-.06
            aug=F.grid_sample(aug,F.affine_grid(angle,aug.shape,align_corners=False),padding_mode="border",align_corners=False)
            aug=(aug*(.94+torch.rand((len(sel),3,1,1))*.12)).clamp(0,1)
            out=model(features(aug))
            with torch.no_grad():
                clean_logits=teacher(features(base))
                retain=(clean_logits.argmax(1)==target)&torch.from_numpy(~red[sel])
            # Keep good predictions on old clean tiles without distilling the red errors.
            dist=(F.kl_div(model(features(base[retain])).log_softmax(1), clean_logits[retain].softmax(1),reduction="batchmean")
                  if retain.any() else 0)
            loss=F.cross_entropy(out,target)+.28*dist
            opt.zero_grad(set_to_none=True);loss.backward();opt.step()
            losses.append(loss.item())
        print("Epoch",ep+1,"loss",round(float(np.mean(losses)),5),flush=True)
        for a in graph.graph.initializer:
            if a.name in weights:
                a.CopyFrom(numpy_helper.from_array(np.ascontiguousarray(weights[a.name].detach().numpy()),a.name))
        onnx.checker.check_model(graph,full_check=True)
        args.output.mkdir(parents=True,exist_ok=True)
        onnx.save(graph,args.output/f"board-cascade-glyph-e{ep+1}.onnx")


if __name__ == "__main__":
    main()
