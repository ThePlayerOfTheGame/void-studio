import sys, struct, lz4.block, zstandard, json
exec(open('rbxmgrep.py').read().split('pats =')[0])
def rdint(b): 
    return [(x>>1) ^ -(x & 1) for x in b]
def deinterleave(raw, n, w):
    return [int.from_bytes(bytes(raw[j*n+i] for j in range(w)),'big') for i in range(n)]
data=open(sys.argv[1],'rb').read()
classes={}; props={}
for name, raw in chunks(data):
    if name==b'INST':
        cid,=struct.unpack('<I',raw[:4]); l,=struct.unpack('<I',raw[4:8]); cname=raw[8:8+l].decode(); p=8+l+1
        n,=struct.unpack('<I',raw[p:p+4]); p+=4
        ids=rdint(deinterleave(raw[p:p+4*n],n,4)); 
        acc=0; refs=[]
        for d in ids: acc+=d; refs.append(acc)
        classes[cid]=(cname,refs)
    elif name==b'PROP':
        cid,=struct.unpack('<I',raw[:4]); l,=struct.unpack('<I',raw[4:8]); pname=raw[8:8+l].decode(); p=8+l; t=raw[p]; p+=1
        if t in (1,29):
            vals=[]
            while p<len(raw):
                ln,=struct.unpack('<I',raw[p:p+4]); vals.append(raw[p+4:p+4+ln]); p+=4+ln
            props[(cid,pname)]=vals
    elif name==b'PRNT':
        p=1; n,=struct.unpack('<I',raw[p:p+4]); p+=4
        a=rdint(deinterleave(raw[p:p+4*n],n,4)); p+=4*n
        b=rdint(deinterleave(raw[p:p+4*n],n,4))
        acc=0; ch=[]; 
        for d in a: acc+=d; ch.append(acc)
        acc=0; par=[]
        for d in b: acc+=d; par.append(acc)
        parent=dict(zip(ch,par))
inst={}
for cid,(cname,refs) in classes.items():
    names=props.get((cid,'Name'),[])
    for i,r in enumerate(refs):
        inst[r]={'class':cname,'name':names[i].decode('utf-8','replace') if i<len(names) else '?','cid':cid,'i':i}
def path(r):
    out=[]
    while r in inst:
        out.append(inst[r]['name']); r=parent.get(r,-1)
    return '/'.join(reversed(out))
want=sys.argv[2]
for r,v in inst.items():
    if v['name'] in want.split(',') and 'Script' in v['class']:
        pth=path(r); print(r, v['class'], pth)
        for pn in ('Source',):
            vals=props.get((v['cid'],pn))
            if vals: 
                b=vals[v['i']]; open('mod_%d.bin'%r,'wb').write(b); print('   ',pn,len(b))
