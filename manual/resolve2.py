import urllib.request, xml.etree.ElementTree as ET, os, json, re, sys
NS={'m':'http://maven.apache.org/POM/4.0.0'}
BASES=['https://maven.google.com/','https://repo1.maven.org/maven2/']
cache={}
def fetch(url):
    if url in cache: return cache[url]
    req=urllib.request.Request(url,headers={'User-Agent':'curl'})
    data=urllib.request.urlopen(req,timeout=60).read()
    cache[url]=data; return data
def pom(g,a,v):
    path=g.replace('.','/')+'/'+a+'/'+v+'/'+a+'-'+v
    for b in BASES:
        try: return b,path,fetch(b+path+'.pom')
        except Exception: pass
    raise Exception('pom not found '+g+':'+a+':'+v)
def vkey(v):
    parts=re.split(r'[.-]',v)
    return [(0,int(p),'') if p.isdigit() else (1,0,p) for p in parts]
def vmax(a,b): return a if vkey(a)>=vkey(b) else b

roots=[
 ('androidx.core','core-ktx','1.13.1'),
 ('androidx.activity','activity-compose','1.9.2'),
 ('androidx.compose.ui','ui','1.7.2'),
 ('androidx.compose.ui','ui-graphics','1.7.2'),
 ('androidx.compose.ui','ui-tooling-preview','1.7.2'),
 ('androidx.compose.foundation','foundation','1.7.2'),
 ('androidx.compose.material3','material3','1.3.0'),
 ('androidx.compose.material','material-icons-extended','1.7.2'),
 ('androidx.lifecycle','lifecycle-runtime-ktx','2.8.4'),
 ('androidx.lifecycle','lifecycle-viewmodel-ktx','2.8.4'),
 ('androidx.media3','media3-exoplayer','1.4.1'),
 ('androidx.media3','media3-exoplayer-hls','1.4.1'),
 ('androidx.media3','media3-exoplayer-dash','1.4.1'),
 ('androidx.media3','media3-ui','1.4.1'),
 ('io.coil-kt','coil-compose','2.7.0'),
 ('org.jetbrains.kotlin','kotlin-stdlib','2.0.20'),
 ('org.jetbrains.kotlinx','kotlinx-coroutines-android','1.7.3'),
]
# pins: force exact versions for compose/lifecycle families
PINS={}
for a in ['ui','ui-android','ui-graphics','ui-graphics-android','ui-text','ui-text-android','ui-unit','ui-unit-android','ui-geometry','ui-geometry-android','ui-util','ui-util-android','ui-tooling-preview','ui-tooling-preview-android']:
    PINS[('androidx.compose.ui',a)]='1.7.2'
for a in ['foundation','foundation-android','foundation-layout','foundation-layout-android']:
    PINS[('androidx.compose.foundation',a)]='1.7.2'
for a in ['animation','animation-android','animation-core','animation-core-android']:
    PINS[('androidx.compose.animation',a)]='1.7.2'
for a in ['runtime','runtime-android','runtime-saveable','runtime-saveable-android']:
    PINS[('androidx.compose.runtime',a)]='1.7.2'
for a in ['material-icons-core','material-icons-core-android','material-icons-extended','material-icons-extended-android','material-ripple','material-ripple-android']:
    PINS[('androidx.compose.material',a)]='1.7.2'
PINS[('androidx.compose.material3','material3')]='1.3.0'
PINS[('androidx.compose.material3','material3-android')]='1.3.0'
PINS[('org.jetbrains.kotlin','kotlin-stdlib')]='2.0.20'
PINS[('org.jetbrains.kotlinx','kotlinx-coroutines-android')]='1.7.3'
PINS[('org.jetbrains.kotlinx','kotlinx-coroutines-core')]='1.7.3'
PINS[('org.jetbrains.kotlinx','kotlinx-coroutines-core-jvm')]='1.7.3'

selected={}
queue=list(roots)
processed={}
def deps_of(g,a,v):
    base,path,data=pom(g,a,v)
    root=ET.fromstring(data)
    props={}
    # walk parents for properties + dependencyManagement
    dm={}
    cur=root; cg,ca,cv=g,a,v
    for _ in range(6):
        pel=cur.find('m:properties',NS)
        if pel is not None:
            for c in pel: props.setdefault(c.tag.split('}')[1],c.text or '')
        dmel=cur.find('m:dependencyManagement/m:dependencies',NS)
        if dmel is not None:
            for d in dmel.findall('m:dependency',NS):
                k=(d.findtext('m:groupId',namespaces=NS),d.findtext('m:artifactId',namespaces=NS))
                if k not in dm: dm[k]=d.findtext('m:version',namespaces=NS)
        parent=cur.find('m:parent',NS)
        if parent is None: break
        cg=parent.findtext('m:groupId',namespaces=NS); ca=parent.findtext('m:artifactId',namespaces=NS); cv=parent.findtext('m:version',namespaces=NS)
        try: _,_,pdata=pom(cg,ca,cv); cur=ET.fromstring(pdata)
        except Exception: break
    props['project.version']=v; props['pom.version']=v
    def sub(s):
        if not s: return s
        for _ in range(5):
            ns=re.sub(r'\$\{([^}]+)\}',lambda m: props.get(m.group(1),m.group(0)),s)
            if ns==s: break
            s=ns
        return s
    out=[]
    deps=root.find('m:dependencies',NS)
    if deps is None: return out
    for d in deps.findall('m:dependency',NS):
        dg=sub(d.findtext('m:groupId',namespaces=NS)); da=sub(d.findtext('m:artifactId',namespaces=NS))
        dv=sub(d.findtext('m:version',namespaces=NS)) or sub(dm.get((dg,da)) or '')
        sc=d.findtext('m:scope',default='compile',namespaces=NS)
        opt=d.findtext('m:optional',default='false',namespaces=NS)
        typ=d.findtext('m:type',default='jar',namespaces=NS)
        if sc in ('test','provided') or opt=='true' or not dv or '$' in dv: continue
        if typ=='pom': continue
        # version ranges: take upper bound-ish
        dv=dv.strip('[]()').split(',')[-1].strip()
        out.append((dg,da,dv))
    return out

while queue:
    g,a,v=queue.pop(0)
    if (g,a) in PINS: v=PINS[(g,a)]
    cur=selected.get((g,a))
    if cur and vkey(cur)>=vkey(v): continue
    selected[(g,a)]=v
    if processed.get((g,a))==v: continue
    processed[(g,a)]=v
    try:
        for d in deps_of(g,a,v): queue.append(d)
    except Exception as e:
        print('WARN deps',g,a,v,e)

os.makedirs('deps2',exist_ok=True)
for f in os.listdir('deps2'): os.remove('deps2/'+f)
for (g,a),v in sorted(selected.items()):
    base,path,data=pom(g,a,v)
    root=ET.fromstring(data)
    packaging=root.findtext('m:packaging',default='jar',namespaces=NS)
    ext='aar' if packaging=='aar' else 'jar'
    dest=f"deps2/{g}-{a}-{v}.{ext}"
    # reuse old download if present
    old=f"deps/{g}-{a}-{v}.{ext}"
    if os.path.exists(old) and os.path.getsize(old)>0:
        import shutil; shutil.copy(old,dest); print('REUSE',dest)
    else:
        blob=fetch(base+path+'.'+ext)
        open(dest,'wb').write(blob); print('DL',dest,len(blob))
print('TOTAL',len(selected))
json.dump({f"{k[0]}:{k[1]}":v for k,v in sorted(selected.items())},open('resolved2.json','w'),indent=1)
