import re
D='app/src/main/java/io/github/brownkemosabe/dynamoscrobble/'
J=D+'SettingsActivity.kt'
L=open(J).read().split('\n')
groups={
 'SettingsDiscover.kt':['selectDiscoverAllFilterSilently','triggerCrateDig','showLinerNotesSheet','showSubgenreDeepDiveSheet','diveDeeperOnArtist','exploreTagInDiscover','saveDiscoverPicks','loadSavedDiscoverPicks','refreshDiscoverPicks','renderDiscoverCards','bindLaneBadge','bindLocalButton','defaultStreamerLabel','launchTrackWithPreference','showStreamerChooserSheet','showDefaultStreamerPicker','addEmptyDiscoverNote','accentOverlayStyleFor','currentAccentColor'],
 'SettingsTrends.kt':['renderTrends','buildProportionRow','showEditPillarsDialog','runSpotifyImport','runAppleMusicImport','runFullBackfillSync'],
 'SettingsSheets.kt':['showMoreMenu','showAccentThemeSheet','showConnectTokenSheet','showConnectLastFmSheet','showConnectDiscogsSheet','showHowToUseSheet','showActivityLogSheet','requestIgnoreBatteryOptimization'],
 'SettingsNow.kt':['renderStatus','refreshSetupChecklist','updateSetupStep','syncNowLive','collapseCrossSourceDuplicates','renderNowLiveHistory','buildHistoryFeedRow','showAllHistorySheet','applyPillStyle','applyAccountPillStyle','parseBracketPrefixed','simplifyMetadataSummary','formatLastScrobble','requestNeededPermissions','startScrobblerServiceIfNeeded','hasAudioAndNotificationPermissions','isIgnoringBatteryOptimizations'],
}
sigre=lambda n: re.compile(rf'^    (?:(?:private|internal) )?(suspend )?fun {n}\(')
removed=set(); out_files={}
def end_of(start):
    # signature may span lines; find the line that ends the signature
    i=start
    while not (L[i].rstrip().endswith('{') or L[i].rstrip().endswith('=')): i+=1
    if L[i].rstrip().endswith('{'):
        return next(j for j in range(i,len(L)) if L[j]=='    }')
    # expression body: until blank line
    j=i
    while L[j+1].strip()!='': j+=1
    return j
for fn,names in groups.items():
    out=[]
    for n in names:
        idx=[i for i,l in enumerate(L) if sigre(n).match(l)]
        assert len(idx)==1,(n,idx)
        s=idx[0]
        while s>0 and re.match(r'^    (//|/\*|\*|@)',L[s-1]): s-=1
        e=end_of(idx[0])
        assert not (set(range(s,e+1))&removed),n
        removed.update(range(s,e+1))
        txt='\n'.join(l[4:] if l.startswith('    ') else l for l in L[s:e+1])
        txt=re.sub(rf'^(?:(?:private|internal) )?(suspend )?fun {n}\(',lambda m:f'internal {m.group(1) or ""}fun SettingsActivity.{n}(',txt,flags=re.M,count=1)
        txt=txt.replace('this@SettingsActivity',f'this@{n}')
        out.append(txt)
    out_files[fn]=out
new=[l for i,l in enumerate(L) if i not in removed]
S='\n'.join(new)
S=re.sub(r'\n{3,}','\n\n',S)
S=re.sub(r'^    private enum class Tone \{[^\n]*\}\n','',S,flags=re.M)
S=re.sub(r'^    private (val|var|lateinit var|fun|const val|class) ',r'    internal \1 ',S,flags=re.M)
open(J,'w').write(S)
hdr=S.split('\nclass SettingsActivity')[0]
imports=[l for l in hdr.split('\n') if l.startswith('import ') or l.startswith('package ')]
imports.append('import io.github.brownkemosabe.dynamoscrobble.SettingsActivity.SettingsFragment')
for fn,out in out_files.items():
    extra='internal enum class Tone { OK, WARN, IDLE }\n\n' if fn=='SettingsNow.kt' else ''
    open(D+fn,'w').write('\n'.join(imports)+'\n\n'+extra+'\n\n'.join(out)+'\n')
    print(fn,sum(len(o.split('\n')) for o in out))
print('activity',len(S.split('\n')))
