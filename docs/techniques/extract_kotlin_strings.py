import re,sys
J=sys.argv[1]; P=sys.argv[2]
src=open(J).read().split('\n')
sx=open(P).read()
existing={}
for m in re.finditer(r'<string name="([^"]+)"[^>]*>(.*?)</string>',sx): existing[m.group(2)]=m.group(1)
names=set(existing.values())
KW=re.compile(r'\.text = |setText\(|Toast\.makeText|setTitle\(|setMessage\(|setPositiveButton\(|setNegativeButton\(|addEmptyDiscoverNote\(|\.hint = |\btext = ')
SKIP=re.compile(r'DynamoQaGate|ServiceStatusStore|Log\.|\blog\(|getString\(|getBoolean|putString|putBoolean|putLong|getLong')
def tokenize(line):
    """yield (start,end,raw) for each string literal, handling ${...} nesting."""
    i=0;n=len(line)
    while i<n:
        if line[i]=='"' and not line.startswith('"""',i):
            j=i+1;d=0
            while j<n:
                c=line[j]
                if d==0:
                    if c=='\\': j+=2; continue
                    if c=='"': break
                    if c=='$' and line[j+1:j+2]=='{': d=1; j+=2; continue
                else:
                    if c=='{': d+=1
                    elif c=='}': d-=1
                    elif c=='"':   # nested literal inside ${}: skip it
                        k=j+1
                        while k<n and line[k]!='"':
                            k+= 2 if line[k]=='\\' else 1
                        j=k
                j+=1
            if j>=n: return
            yield i,j+1,line[i+1:j]
            i=j+1
        elif line.startswith('"""',i): return
        elif line[i]=="'" and i+2<n and line[i+2]=="'": i+=3
        else: i+=1
def slug(t):
    w=re.sub(r'\$\{.*?\}|\$\w+','',t); w=re.sub(r'[^A-Za-z0-9]+','_',w).strip('_').lower()[:30].strip('_') or 'text'
    base='ui_'+w; n=base;i=2
    while n in names: n=f'{base}_{i}';i+=1
    names.add(n);return n
def conv(raw):
    args=[];out='';i=0
    while i<len(raw):
        c=raw[i]
        if c=='\\' and i+1<len(raw):
            n=raw[i+1]
            if n=='$': out+='$'
            elif n in 'n"\\': out+='\\'+n
            elif n=='u': out+=raw[i:i+6]; i+=4
            elif n=="'": out+="\\'"
            else: return None
            i+=2;continue
        if c=='$':
            if raw[i+1:i+2]=='{':
                d=1;j=i+2
                while j<len(raw) and d:
                    d+=(raw[j]=='{')-(raw[j]=='}'); j+=1
                expr=raw[i+2:j-1]
                args.append(expr); out+=f'%{len(args)}$s'; i=j; continue
            m=re.match(r'\$([A-Za-z_]\w*)',raw[i:])
            if m: args.append(m.group(1)); out+=f'%{len(args)}$s'; i+=len(m.group(0)); continue
        if c=='%': out+='%%'
        elif c=="'": out+="\\'"
        elif c=='&': out+='&amp;'
        elif c=='<': out+='&lt;'
        elif c=='>': out+='&gt;'
        else: out+=c
        i+=1
    return out,args
new=[];changed=0
for idx,line in enumerate(src):
    prev=' '.join(src[max(0,idx-3):idx])
    solo=re.fullmatch(r'\s*"(?:[^"\\]|\\.)*",?\s*',line) and re.search(r'Toast\.makeText\(|setMessage\(|setTitle\(',prev)
    if not (KW.search(line) or solo) or SKIP.search(line): continue
    toks=list(tokenize(line))
    for s,e,raw in reversed(toks):
        plain=re.sub(r'\$\{.*\}|\$\w+','',raw)
        if not re.search(r'[A-Za-z]{2}',plain): continue
        r=conv(raw)
        if r is None: continue
        xml,args=r
        if not args: xml=xml.replace('%%','%')
        if xml in existing: nm=existing[xml]
        else:
            nm=slug(raw); existing[xml]=nm
            fmt='' if args else (' formatted="false"' if '%' in xml else '')
            new.append(f'    <string name="{nm}"{fmt}>{xml}</string>')
        rep=f'getString(R.string.{nm}'+''.join(', '+a for a in args)+')'
        line=line[:s]+rep+line[e:]; changed+=1
    src[idx]=line
open(J,'w').write('\n'.join(src))
open(P,'w').write(sx.replace('</resources>','\n'.join(new)+'\n</resources>'))
print(changed,len(new))
