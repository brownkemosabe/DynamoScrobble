from recount import *
M=json.load(open('metrics.json')); now=M['now']; TODAY=dt.datetime.fromtimestamp(now,Z).date(); assert M['zone']=='Asia/Kolkata'
A=[r for r in c.execute("SELECT listened_at,source,artist,title,album,norm_artist,norm_title,duration_ms,release_mbid,recording_mbid,id,spotify_uri,genres_json FROM scrobble_history ORDER BY listened_at DESC,id DESC")]
A0=A; X=spoken_out(A,1,2,3,5,6,9,11); A=[r for i,r in enumerate(A) if i not in X]; R=A
G={(n,g):(b,s) for n,g,b,s in M['genreOf']}
def gk(g): return json.dumps(json.loads(g or '[]'),separators=(',',':'),ensure_ascii=False)
def day(t): return dt.datetime.fromtimestamp(t,Z).date()
def player(r):
    l=r[1].strip().lower(); u=r[11].lower()
    for keys,name in ((('poweramp',),'Poweramp'),(('youtube','yt music','ytmusic'),'YouTube Music')):
        if any(k in l for k in keys): return name
    if 'spotify' in l or 'spotify' in u: return 'Spotify'
    for k,n in (('tunein','TuneIn Radio'),('tidal','Tidal'),('apple','Apple Music'),('netflix','Other Media')):
        if k in l: return n
    return None if (not l or any(k in l for k in ('import','listenbrainz','last.fm','lastfm'))) else r[1].strip()
bad=0
def eq(rng,name,app,mine,show=False):
    global bad
    ok=app==mine; bad+=not ok
    print(f"{rng:7} {name:18} {'match' if ok else 'DIFFERENT'}"+('' if ok else f"  app {app if show else '-'} count {mine if show else '-'}"))
def counts(l): return [x[-1] for x in l]
def dup(a,b): d=abs(a[0]-b[0]); return a[5]==b[5] and a[6]==b[6] and (d<=90 or (d<=600 and a[1].lower()!=b[1].lower()))
def albkey(r): return key(r[4])
def sitting(rows):
    seq=[]  # oldest first, one entry per play whichever sources report it; the report that knows the album stays
    for r in rows[::-1]:
        hit=next((i for i in range(len(seq)-1,max(-1,len(seq)-9),-1) if dup(seq[i],r)),None)
        if hit is None: seq.append(r)
        elif not seq[hit][4].strip() and r[4].strip(): seq[hit]=r
    best=(0,0); run=[]
    def end():
        nonlocal best,run
        if run and len({x[6] for x in run})>=4 and real(run[0][5]) and ralb(run[0][4]):
            mins=sum(x[7] for x in run)/60000 if all(x[7]>0 for x in run) else -1
            best=max(best,(len({x[6] for x in run}),int(mins+.5) if mins>=0 else 0))
        run=[]
    for r in seq:
        if not r[4].strip(): end(); continue
        if run:
            p=run[-1]; same=(p[5]==r[5] or (p[8].strip() and p[8]==r[8])) and albkey(p)==albkey(r)
            if not (same and r[0]-(p[0]+max(0,p[7])//1000)<=1800): end()
        run.append(r)
    end(); return best
import recount; recount.R=R
for rng in ('7','30','365','-1','custom'):
    m=M[rng]; lo,hi=m['from'],m['until']; rows=[r for r in R if lo<=r[0]<hi]; n=len(rows)
    eq(rng,'plays',m['plays'],n,1); eq(rng,'listening hours',round(m['hours'],6),round(sum(r[7] if r[7]>0 else 210000 for r in rows)/3.6e6,6),1)
    eq(rng,'artists',m['artists'],len({r[5] for r in rows if real(r[5])}),1); eq(rng,'songs',m['tracks'],len({(r[5],r[6]) for r in rows}),1)
    ac=collections.Counter(r[5] for r in rows); nm={}
    for r in rows: nm.setdefault(r[5],r[2])
    eq(rng,'top artists',counts(m['topArtists']),sorted((v for k,v in ac.items() if rn(nm[k])),reverse=True)[:8]); eq(rng,'top artist names',all(ac[k]==x[1] for x in m['topArtists'] for k in [next((k for k in nm if nm[k]==x[0]),None)]),True)
    tc=collections.Counter((r[5],r[6]) for r in rows); tn={}
    for r in rows: tn.setdefault((r[5],r[6]),(r[2],r[3]))
    eq(rng,'top songs',counts(m['topTracks']),sorted((v for k,v in tc.items() if rn(tn[k][0]) and rn(tn[k][1])),reverse=True)[:10])
    pc=collections.Counter(p for p in map(player,rows) if p); eq(rng,'players',counts(m['players']),sorted(pc.values(),reverse=True)[:6]); eq(rng,'player names',all(pc[a]==b for a,b in m['players']),True)
    hc=[0]*24
    for r in rows: hc[dt.datetime.fromtimestamp(r[0],Z).hour]+=1
    eq(rng,'clock',m['hourly'],hc); eq(rng,'clock adds up',sum(m['hourly']),n,1)
    dc=collections.Counter(day(r[0]) for r in rows); eq(rng,'activity by day',{dt.date(1970,1,1)+dt.timedelta(seconds=a):b for a,b in m['daily']},dict(dc))
    gc=collections.Counter(); sc=collections.Counter(); tg=0; miss=0
    for r in rows:
        v=G.get((r[5],gk(r[12])))
        if v is None: miss+=1; continue
        tg+=bool(v[0]); gc.update(v[0]); sc.update(v[1])
    eq(rng,'genre lookups',miss,0,1); eq(rng,'known genres',m['tagged'],tg,1); eq(rng,'genres',counts(m['genres']),sorted(gc.values(),reverse=True)[:10]); eq(rng,'number of genres',m['genreCount'],len(gc),1); eq(rng,'plays naming a player',m['playerPlays'],sum(pc.values()),1); eq(rng,'styles',counts(m['styles']),sorted(sc.values(),reverse=True)[:12])
    md=m['returns']['min']; _,g,_,res=compute(lo,hi,md); eq(rng,'top albums',counts(m['topAlbums']),sorted((len(v) for v in g.values()),reverse=True)[:6])
    ref=m['returns']
    if ref['songs']:
        d=collections.defaultdict(set); lt={}
        for r in rows: d[(r[5],r[6])].add(day(r[0])); lt.setdefault((r[5],r[6]),(r[0],r[2],r[3]))
        want=sorted(((-len(v),-lt[k][0],k) for k,v in d.items() if len(v)>=md and real(k[0]) and rn(lt[k][1]) and rn(lt[k][2])))[:4]; eq(rng,'albums qualify',0,len(res),1)
        eq(rng,'songs returned to',[(x[0],x[1],x[2]) for x in ref['items']],[(k[0],k[1],-a) for a,b,k in want]); new=[not any(r[0]<lo and (r[5],r[6])==k for r in A) for a,b,k in want]
    else:
        eq(rng,'records returned to',[(x[1],x[2]) for x in ref['items']],[(k[1],a) for a,b,cx,k in res[:4]])
        mem=[{r[5] for r in g[k]} for a,b,cx,k in res[:4]]; new=[not any(r[0]<lo and r[5] in s and r[4].strip() and key(r[4])==k[1] for r in A) for s,(a,b,cx,k) in zip(mem,res[:4])]
    eq(rng,'marked new',[x[3] for x in ref['items']],new if lo>0 else [False]*len(ref['items']))
    eq(rng,'left out',ref['noAlbum'],sum(not r[4].strip() for r in rows),1); s=ref['sitting']; eq(rng,'longest sitting',(s[0],max(0,s[1])) if s else (0,0),sitting(rows),1); eq(rng,'quality check',m['qa'],True)
    if lo>0:
        has=any(r[0]<lo for r in A); old={r[5] for r in A if r[0]<lo}; cand={r[5] for r in A if lo<=r[0]<hi and (r[9] or 'youtube' not in r[1].lower())}
        eq(rng,'new artists',m['newArtists'],len({a for a in cand if a not in old and real(a)}) if has else -1,1)
    print(f"{rng:7} app time {m['ms']} ms, panel {m['returnsMs']} ms")
s7=M['7']['from']; wk=[r for r in R if r[0]>=s7]; old={r[5] for r in A if r[0]<s7}; oldS={(r[5],r[6]) for r in A if r[0]<s7}; W=M['week']
eq('week','plays = 7 days',W['plays'],M['7']['plays'],1); eq('week','week before',W['before'],sum(s7-7*86400<=r[0]<now-7*86400 for r in R if r[0]<s7),1)
prov=collections.defaultdict(bool)
for r in wk: prov[r[5]]|=bool(r[9].strip()) or 'youtube' not in r[1].lower()
eq('week','new artists',W['artists'],sum(1 for a,p in prov.items() if p and real(a) and a not in old),1); eq('week','new songs',W['songs'],len({(r[5],r[6]) for r in wk if real(r[5]) and real(r[6])}-oldS),1); eq('week','agrees with 7 days',W['artists'],M['7']['newArtists'],1)
P=M['profile']; H=[r for r in A if 946684800<=r[0]<=now+86400]; days=sorted({day(r[0]) for r in H if day(r[0])<=TODAY}); run=lon=1
for a,b in zip(days,days[1:]):
    run=run+1 if (b-a).days==1 else 1; lon=max(lon,run)
eq('all','longest streak',P['longest'],lon,1); eq('all','current streak',P['current'],run if (TODAY-days[-1]).days<=1 else 0,1)
eq('all','songs',P['songs'],len({(r[5],r[6]) for r in H if real(r[5]) and real(r[6])}),1); eq('all','artists',P['artists'],len({r[5] for r in H if real(r[5])}),1)
_,g,_,_=compute(0,now+86400,3); eq('all','albums',P['albums'],len(g),1)
wk0=start(TODAY-dt.timedelta(6)); W7=[r for r in H if r[0]>=wk0]; best=0
for k in {(r[5],r[6]) for r in W7 if rn(r[2]) and rn(r[3]) and pl(r[2])}:
    kept=[]
    for r in [r for r in W7 if (r[5],r[6])==k]:
        if not kept or not dup(kept[-1],r): kept.append(r)
    best=max(best,len(kept))
eq('week','most played',P['top'],best if best>=3 else 0,1)
eq('all','left out',M['leftOut'],len(X),1); eq('today','plays',M['today'],sum(r[0]>=start(TODAY) for r in R),1)
print('stamp unchanged during the count:',M['stampBefore']==M['stampAfter'],'| differences:',bad)
