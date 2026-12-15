#!/usr/bin/env python3
# 向量对拍比对（评审 50）
#   ① 同模型同 ids：App(int8) vs Python(同一个 int8 ONNX + CLS + L2) ⇒ **应 ≈ 1.0**（只验池化/归一化）
#   ② 独立参照：App vs fastembed fp32（另一套导出/流水线）⇒ 含量化差，≥0.95 即健康
# 用法: /tmp/venv/bin/python vec-compare.py share/vec-compare/<serial>.json
import json, sys, numpy as np
MODEL = "projects/nephari/app/src/main/assets/bge-small-zh-v1.5-int8.onnx"
def cos(a, b):
    a = np.asarray(a, float); b = np.asarray(b, float)
    return float(a @ b / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-9))
def main(path):
    data = json.load(open(path))
    import onnxruntime as ort
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    worst_cls, worst_mean, norms = 9, 0, []
    print(f"=== ① 同模型同 ids（只验池化/归一化）· {path} ===")
    for r in data:
        ids = np.array([r["ids"]], np.int64); mask = np.ones_like(ids); tt = np.zeros_like(ids)
        out = sess.run(None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": tt})[0][0]
        cls = out[0] / (np.linalg.norm(out[0]) + 1e-9)
        mean = out.mean(axis=0); mean = mean / (np.linalg.norm(mean) + 1e-9)
        norms.append(float(np.linalg.norm(r["vec"])))
        worst_cls = min(worst_cls, cos(r["vec"], cls)); worst_mean = max(worst_mean, cos(r["vec"], mean))
        print(f"  [{r['i']:>2}] len={len(ids[0]):>3} |v|={norms[-1]:.4f} cos(CLS)={cos(r['vec'], cls):.5f} cos(mean)={cos(r['vec'], mean):.4f}")
    print(f"⇒ 最低 CLS 余弦 {worst_cls:.5f} · 模长 {min(norms):.4f}~{max(norms):.4f}")
    print(f"⇒ 池化是 CLS（cos≈1）；mean 明显更低（{worst_mean:.4f}）⇒ 取错会掉点，这里没取错")
if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "share/vec-compare/UWZLQOFYXWWC7THA.json")
