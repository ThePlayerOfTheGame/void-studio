import sys, struct
OPS="NOP BREAK LOADNIL LOADB LOADN LOADK MOVE GETGLOBAL SETGLOBAL GETUPVAL SETUPVAL CLOSEUPVALS GETIMPORT GETTABLE SETTABLE GETTABLEKS SETTABLEKS GETTABLEN SETTABLEN NEWCLOSURE NAMECALL CALL RETURN JUMP JUMPBACK JUMPIF JUMPIFNOT JUMPIFEQ JUMPIFLE JUMPIFLT JUMPIFNOTEQ JUMPIFNOTLE JUMPIFNOTLT ADD SUB MUL DIV MOD POW ADDK SUBK MULK DIVK MODK POWK AND OR ANDK ORK CONCAT NOT MINUS LENGTH NEWTABLE DUPTABLE SETLIST FORNPREP FORNLOOP FORGLOOP FORGPREP_INEXT FASTCALL3 FORGPREP_NEXT NATIVECALL GETVARARGS DUPCLOSURE PREPVARARGS LOADKX JUMPX FASTCALL COVERAGE CAPTURE SUBRK DIVRK FASTCALL1 FASTCALL2 FASTCALL2K FORGPREP JUMPXEQKNIL JUMPXEQKB JUMPXEQKN JUMPXEQKS IDIV IDIVK".split()
AUX={"GETGLOBAL","SETGLOBAL","GETIMPORT","GETTABLEKS","SETTABLEKS","NAMECALL","JUMPIFEQ","JUMPIFLE","JUMPIFLT","JUMPIFNOTEQ","JUMPIFNOTLE","JUMPIFNOTLT","NEWTABLE","SETLIST","FORGLOOP","LOADKX","FASTCALL2","FASTCALL2K","FASTCALL3","JUMPXEQKNIL","JUMPXEQKB","JUMPXEQKN","JUMPXEQKS"}
b=open(sys.argv[1],'rb').read(); p=0
def u8():
    global p; v=b[p]; p+=1; return v
def var():
    global p; r=0; s=0
    while True:
        c=b[p]; p+=1; r|=(c&127)<<s; s+=7
        if not c&128: return r
ver=u8(); tv=u8() if ver>=4 else 0
strs=[None]+[ (lambda n: (globals().__setitem__('p',p+n), b[p-n:p].decode('utf-8','replace'))[1] if False else None)(0) for _ in []]
n=var(); S=[None]
for _ in range(n):
    l=var(); S.append(b[p:p+l].decode('utf-8','replace')); p+=l
if tv>=3:
    while True:
        i=u8()
        if i==0: break
        var()
print('version',ver,'types',tv,'strings',len(S)-1)
np_=var(); protos=[]
for pi in range(np_):
    psize=var() if ver>=7 else 0
    pstart=p
    maxst,nparams,nups,isva=u8(),u8(),u8(),u8()
    if ver>=4:
        flags=u8(); ts=var(); p+=ts
    sc=var(); code=list(struct.unpack('<%dI'%sc,b[p:p+4*sc])); p+=4*sc
    sk=var(); K=[]
    for _ in range(sk):
        t=u8()
        if t==0: K.append(None)
        elif t==1: K.append(bool(u8()))
        elif t==2: K.append(struct.unpack('<d',b[p:p+8])[0]); p+=8
        elif t==3: K.append(S[var()])
        elif t==4: v=struct.unpack('<I',b[p:p+4])[0]; p+=4; K.append(('import',v))
        elif t==5: n2=var(); K.append(('table',[var() for _ in range(n2)]))
        elif t==6: K.append(('closure',var()))
        elif t==7: K.append(('vector',struct.unpack('<4f',b[p:p+16]))); p+=16
        elif t==8:
            n2=var(); ent=[]
            for _ in range(n2):
                kk=var(); vv=struct.unpack('<i',b[p:p+4])[0]; p+=4; ent.append((kk,vv))
            K.append(('tablek',ent))
        else: raise SystemExit('proto %d const %d type %d at %d K=%r next=%s'%(pi,len(K),t,p,K[-6:],b[p-1:p+12].hex(' ')))
    try:
        spn=var(); kids=[var() for _ in range(spn)]
        line=var(); dn=S[var()] 
    except Exception:
        kids=[]; line=-1; dn='?'
    if psize: p=pstart+psize
    else:
        if u8():
            lg=u8(); p+=sc; p+=4*(((sc-1)>>lg)+1)
        if u8():
            for _ in range(var()): var(); var(); var(); u8()
            for _ in range(var()): var()
    protos.append(dict(name=dn,code=code,K=K,kids=kids,line=line,np=nparams))
main=var()
def kstr(k):
    if isinstance(k,tuple) and k[0]=='import':
        v=k[1]; c=v>>30; ids=[(v>>20)&1023,(v>>10)&1023,v&1023][:c]
        return '.'.join(str(protos_K[i]) for i in ids)
    return repr(k)
for i,pr in enumerate(protos):
    protos_K=pr['K']
    print('\n== proto %d %s (line %d) params %d'%(i,pr['name'],pr['line'],pr['np']))
    code=pr['code']; j=0
    while j<len(code):
        ins=code[j]; op=ins&255; name=OPS[op] if op<len(OPS) else 'OP%d'%op
        A=(ins>>8)&255; B=(ins>>16)&255; C=(ins>>24)&255; D=ins>>16
        if D>=32768: D-=65536
        aux=code[j+1] if name in AUX and j+1<len(code) else None
        s='%4d %-12s A%d B%d C%d D%d'%(j,name,A,B,C,D)
        if name in ('LOADK',): s+='  ; '+kstr(pr['K'][D])
        if name in ('GETIMPORT',): s+='  ; '+kstr(pr['K'][D])
        if name in ('GETTABLEKS','SETTABLEKS','NAMECALL','GETGLOBAL','SETGLOBAL'): s+='  ; '+kstr(pr['K'][aux])
        if name in ('ADDK','SUBK','MULK','DIVK','MODK','POWK','ANDK','ORK','IDIVK'): s+='  ; '+kstr(pr['K'][C])
        if name in ('SUBRK','DIVRK'): s+='  ; K'+kstr(pr['K'][B])
        if name=='LOADN': s+='  ; %d'%D
        if name.startswith('JUMPIF') and aux is not None: s+='  ; vs R%d -> %d'%(aux, j+1+D)
        elif name.startswith('JUMP') and name not in ('JUMPX',): s+='  -> %d'%(j+1+D)
        if name in ('GETUPVAL','SETUPVAL'): s+='  ; upval %d'%B
        if name=='DUPTABLE': s+='  ; '+kstr(pr['K'][D])
        if name=='FASTCALL2K': s+='  ; '+kstr(pr['K'][aux])
        if name=='JUMPXEQKN': s+='  ; '+kstr(pr['K'][aux&0xffffff])
        print(s)
        j+=2 if aux is not None else 1
