import json, sqlite3, sys
import numpy as np, onnxruntime as ort
sys.path.insert(0, "/tmp")
from exp_tok import WordPiece

VOCAB="/home/dev/nephari/repo/app/src/main/assets/nephari-vocab.txt"
MODEL="/home/dev/nephari/repo/app/src/main/assets/bge-small-zh-v1.5-int8.onnx"
DB="/home/dev/.agent-legacy/memory/memory.db"
tok=WordPiece(VOCAB); sess=ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

def embed(texts, batch=8):
    vs=[]
    for i in range(0,len(texts),batch):
        ch=texts[i:i+batch]; enc=[tok.encode(t) for t in ch]; mx=max(len(e[0]) for e in enc)
        ids=[e[0]+[0]*(mx-len(e[0])) for e in enc]; msk=[e[1]+[0]*(mx-len(e[1])) for e in enc]
        out=sess.run(None,{"input_ids":ids,"attention_mask":msk,"token_type_ids":[[0]*mx for _ in ids]})[0]
        for j in range(len(ch)):
            v=out[j][0].astype(np.float32); n=np.linalg.norm(v); vs.append(v/n if n>0 else v)
    return np.array(vs)

conn=sqlite3.connect(DB)
rows=conn.execute("select id,content,keywords from memories where status='active'").fetchall()
texts=[r[1] for r in rows]; docv=embed(texts)
qs=[]
for i,r in enumerate(rows):
    kws=json.loads(r[2]) if r[2] else []
    if kws: qs.append((i, kws[0] if len(kws)==1 else " ".join(kws[:2])))
rng=np.random.default_rng(42); sel=rng.choice(len(qs), size=min(60,len(qs)), replace=False)
qs=[qs[i] for i in sel]; qv=embed([q for _,q in qs])

def run(k, cap=None):
    hit=0; top1=0; chars=0; tchars=0
    for qi,(target,q) in enumerate(qs):
        sims=docv@qv[qi]; order=np.argsort(-sims)[:k]
        hit += target in order; top1 += order[0]==target
        for j in order:
            c = texts[j] if cap is None else texts[j][:cap]
            chars += len(c)
            if j==target: tchars += len(c)
    n=len(qs)
    return dict(k=k, cap=cap, hit=hit/n, top1=top1/n, chars=chars/n,
                tokens=(chars/n)/1.5, prec=(tchars/chars if chars else 0))

print(f"{'k':>2} {'截断':>6} {'hit@k':>6} {'top1':>6} {'注入字':>7} {'tokens':>7} {'精确率(按字数)':>12}")
for k in (3,5,8):
    for cap in (None, 400, 200):
        r=run(k,cap)
        print(f"{k:>2} {str(cap or '-'):>6} {r['hit']:>5.0%} {r['top1']:>5.0%} "
              f"{r['chars']:>7.0f} {r['tokens']:>7.0f} {r['prec']:>11.1%}")
