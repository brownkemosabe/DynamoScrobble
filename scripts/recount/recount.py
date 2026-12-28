import sqlite3,re,unicodedata,collections,datetime as dt,sys,json,time
from zoneinfo import ZoneInfo
Z=ZoneInfo('Asia/Kolkata'); I=re.IGNORECASE
ED=re.compile(r'\s*[\(\[]\s*(remaster(?:ed)?(?:\s+\d{4})?|\d{4}\s+remaster(?:ed)?|deluxe(?:\s+edition)?|expanded(?:\s+edition)?|special\s+edition|explicit|clean|single|apple\s+music\s+edition|bonus\s+track(?:s)?|mono|stereo|from\s+"[^"]+")\s*[\)\]]',I)
DR=re.compile(r'\s+[-–—]\s*(?:\d{4}\s+)?(?:remaster(?:ed)?|radio\s+edit|single\s+version|album\s+version|mono|stereo).*$',I)
FT=re.compile(r'(?:\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring|with)\s+[^\)\]]+[\)\]]?|\s+(?:feat\.?|ft\.?|featuring)\s+.+$)',I)
def nt(s,_c={}):
    if s in _c: return _c[s]
    x=unicodedata.normalize('NFKC',s.strip()); x=FT.sub('',DR.sub('',ED.sub('',x)))
    x=''.join(c if (unicodedata.category(c)[0]=='L' or unicodedata.category(c)=='Nd' or c.isspace()) else ' ' for c in x)
    r=re.sub(r'\s+',' ',x).strip().lower(); _c[s]=r; return r
def key(s): return nt(s) or s.strip().lower()
PH={"unknown","unknown artist","<unknown>","[unknown]","various artists","various","null","n/a","no artist","advertisement","spotify","unknown title","unknown track","[no artist]"}
PA=re.compile(r'^(?:<\s*unknown\s*>|\[\s*unknown\s*\]|\(\s*unknown\s*\)|unknown(?:\s+artists?)?|artist\s+unknown|no\s+artist|<\s*no\s+artist\s*>|various(?:\s+artists?)?|va|n/?a|none|null|untitled|-+|\?+)$',I)
def rn(n): n=n.strip().lower(); return bool(n) and n not in PH and any(c.isalnum() for c in n)
PN={nt(p) for p in PH}
def real(n): return rn(n) and n not in PN and not PA.match(n.strip())
def ralb(a): k=nt(a); return rn(k) if k else not PA.match(a.strip())
SP=re.compile(r'\b(podcast|episode|ep\.? ?\d+|audiobook|full episode|full movie)\b',I)
def pl(n): n=n.strip(); return 1<=len(n)<=60 and len(re.split(r'\s+',n))<=8 and not re.search(r'[:?|]|\.\.\.|…',n)
def credit(a): parts=re.split(r'\s*[,&]\s*',a); return pl(a) or (len(a)<=120 and len(parts)>1 and all(pl(x) for x in parts))
def music(s,a,t,m): return bool(m.strip()) or 'youtube' not in s.lower() or (credit(a) and not SP.search(t))
c=sqlite3.connect('databases/dynamoscrobble.db')
def spoken_out(rows, src, art, tit, nart, ntit, mbid, uri=None):
    """Which rows are not music: whole channels first, then single plays with a sign of their own."""
    seen=collections.defaultdict(list)
    for i,r in enumerate(rows): seen[r[nart]].append(i)
    out=set()
    for a,idx in seen.items():
        vid=[i for i in idx if 'youtube' in rows[i][src].lower()]
        if vid and not any(rows[i][mbid].strip() for i in idx):
            if re.search(r'\bpodcasts?\b',rows[idx[0]][art],I) or len({rows[i][ntit] for i in vid if SP.search(rows[i][tit])})>=2: out|=set(idx)
    app=re.compile('podcast|audible|castbox|pocketcasts|antennapod|audiobook|netflix|primevideo|amazon.avod|hotstar|disney|hbomax|hulu',I)
    for i,r in enumerate(rows):
        if r[mbid].strip(): continue
        u=r[uri].lower() if uri else ''
        if app.search(r[src]) or 'episode' in u or 'spotify:show' in u or '/show/' in u or not music(r[src],r[art],r[tit],''): out.add(i)
    return out
_all=[r for r in c.execute("SELECT listened_at,source,artist,title,album,norm_artist,norm_title,duration_ms,release_mbid,recording_mbid,id,spotify_uri FROM scrobble_history ORDER BY listened_at DESC,id DESC")]
_out=spoken_out(_all,1,2,3,5,6,9,11)
R=[r for i,r in enumerate(_all) if i not in _out]
today=dt.datetime.fromtimestamp(c.execute("SELECT MAX(listened_at) FROM scrobble_history").fetchone()[0],Z).date()
def start(d): return int(dt.datetime(d.year,d.month,d.day,tzinfo=Z).timestamp())
RANGES={'7 days':(start(today-dt.timedelta(6)),1<<62,2),'30 days':(start(today-dt.timedelta(29)),1<<62,2),'1 year':(start(today-dt.timedelta(364)),1<<62,3),'All Time':(0,1<<62,3),
 'custom':(start(today-dt.timedelta(100)),start(today-dt.timedelta(40)),3)}
def compute(lo,hi,md):
    rows=[r for r in R if lo<=r[0]<hi]; b=collections.defaultdict(list)
    for r in rows:
        if r[4].strip(): b[(r[5],r[4],r[8])].append(r)
    byrel=collections.defaultdict(lambda:collections.Counter())
    cnt=collections.defaultdict(lambda:collections.Counter()); ids=collections.defaultdict(set)
    for (a,al,rel),v in b.items():
        if rel.strip() and real(a): ids[rel].add(a); cnt[(rel,key(al))][a]+=len(v)
    own={}
    for k,ct in cnt.items():
        if len(ids[k[0]])>1 and len(ct)>1: own[k]=ct
    amb=0; g=collections.defaultdict(list)
    for (a,al,rel),v in b.items():
        o=a; ct=own.get((rel,key(al)))
        if ct:
            m=max(ct.values()); w=[x for x in ct if ct[x]==m]; o=sorted(w)[0]; amb+=len(w)>1
        if real(o) and ralb(al): g[(o,key(al))]+=v
    top=sorted(g,key=lambda k:-len(g[k]))[:6]
    res=[]
    for k,v in g.items():
        if len(v)<2*md: continue
        d=collections.defaultdict(set)
        for r in v: d[dt.datetime.fromtimestamp(r[0],Z).date()].add(r[6])
        n=sum(len(s)>1 for s in d.values())
        if n>=md: res.append((n,len({r[6] for r in v}),max(r[0] for r in v),k))
    res.sort(reverse=True)
    return rows,g,top,res
if __name__=='__main__':
    for n,(lo,hi,md) in RANGES.items():
        rows,g,top,res=compute(lo,hi,md); lead=[x[3] for x in res[:4]]
        print(f"{n}: plays {len(rows)}, qualifying albums {len(res)}, shown {len(lead)}, shared with Top albums (6) {len(set(lead)&set(top))}, shared with its first four {len(set(lead)&set(top[:4]))}, days {[x[0] for x in res[:4]]}, no album {sum(not r[4].strip() for r in rows)}")
