"""RUAccent 2.0 small (MIT, ruaccent/accentuator-v2) → файлы для телефона: сеть int8, таблица чтений int8, один json со
словами, правилами и морфологией. Рядом: src/ — пакет ruaccent 2.0.0, m/homograph_small — модель. Итог — out/."""
import sys,json,gzip,numpy as np,os,shutil
sys.path.insert(0,'src')
from ruaccent.v2.homograph import OnePass
from onnxruntime.quantization import quantize_dynamic, QuantType
O='out'; os.makedirs(O,exist_ok=True); M='m/homograph_'+(sys.argv[1] if len(sys.argv)>1 else 'medium')   # 3.20–3.21: small
if not os.path.exists(O+'/model.onnx'):
    quantize_dynamic(M+'/ctx_multi.onnx',O+'/model.onnx',weight_type=QuantType.QInt8)
hp=OnePass(M); tags=hp.morph_tags
words=sorted(hp.cands); rows=[]; W={}
for k in words:
    cs=hp.cands[k]
    if len(cs)<2: continue
    W[k]={'v':cs,'r':len(rows)}; rows+= [hp.vid[v] for v in cs]
T=hp.vt[rows].astype(np.float32); s=np.abs(T).max(1,keepdims=True)/127; q=np.round(T/s).astype(np.int8)
with open(O+'/var.bin','wb') as f: f.write(np.array(T.shape,dtype='<u4').tobytes()+s.astype('<f4').tobytes()+q.tobytes())
# проверка по морфологии заранее: для каждого слова и метки — какие чтения с ней совместимы
n=0
for k,e in W.items():
    m={}
    for i,t in enumerate(tags):
        v,ok=hp.checker.verdict(k,None,t,e['v'])
        if ok and len(ok)<len(e['v']): m[str(i)]=[e['v'].index(x) for x in ok]
    if m: e['m']=m; n+=1
    b=hp.majority.get(k)
    if b in e['v']: e['b']=e['v'].index(b)
P={k:{str(tags.index(t)):v for t,v in d.items() if t in tags} for k,d in hp.pick_by_tag.items() if k not in W}
D='src/ruaccent/v2/data/'
meta=dict(scale=hp.scale,max_word=hp.mw,t=hp.temperature,t_major=hp.t_major,t_minor=hp.t_minor,tag=hp.mg_tag,conf=hp.mg_conf,cls=hp.cls,sep=hp.sep)
json.dump(dict(meta=meta,words=W,pick=P,case=json.load(open(D+'case_pins.json')),ngram=json.load(open(D+'ngram_pins.json'))),open(O+'/words.json','w'),ensure_ascii=False,separators=(',',':'))
t=json.load(open(M+'/tokenizer/tokenizer.json')); json.dump({'normalizer':t.get('normalizer'),'added_tokens':[{'content':a['content'],'id':a['id']} for a in t['added_tokens']],'model':{'vocab':t['model']['vocab'],'merges':[' '.join(x) if isinstance(x,list) else x for x in t['model']['merges']]}},open(O+'/tokenizer.json','w'),ensure_ascii=False,separators=(',',':'))
print(len(W),'слов,',T.shape,'с проверкой по форме',n,'только по форме',len(P),meta)
