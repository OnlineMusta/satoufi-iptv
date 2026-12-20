import os, re, zipfile, shutil, subprocess, glob, sys
ROOT=os.path.dirname(os.path.abspath(__file__))
os.chdir(ROOT)
SDK=os.path.expanduser('~/workspace/android-tools/sdk')
AAPT2=f'{SDK}/build-tools/34.0.0/aapt2'
D8=f'{SDK}/build-tools/34.0.0/d8'
ZIPALIGN=f'{SDK}/build-tools/34.0.0/zipalign'
APKSIGNER=f'{SDK}/build-tools/34.0.0/apksigner'
ANDROID_JAR=f'{SDK}/platforms/android-34/android.jar'
JAVA=os.path.expanduser('~/workspace/android-tools/jdk17/bin/java')
JAVAC=os.path.expanduser('~/workspace/android-tools/jdk17/bin/javac')
KEYTOOL=os.path.expanduser('~/workspace/android-tools/jdk17/bin/keytool')
def run(cmd, **kw):
    kw.setdefault('env',{**os.environ,'PATH':os.path.expanduser('~/workspace/android-tools/jdk17/bin:')+os.environ['PATH'],'JAVA_HOME':os.path.expanduser('~/workspace/android-tools/jdk17')})
    print('+', ' '.join(cmd[:6]), '...' if len(cmd)>6 else '')
    r=subprocess.run(cmd, capture_output=True, text=True, **kw)
    if r.returncode!=0:
        print(r.stdout[-4000:]); print(r.stderr[-4000:]); sys.exit(r.returncode)
    return r
def ver_key(v):
    return [int(x) if x.isdigit() else x for x in re.split(r'[.-]',v)]
# deps2: resolved by resolve2.py (max-version wins, Compose 1.7.2 pinned)
deps=sorted(os.listdir('deps2'))
print('deps used',len(deps))
for d in ['jars','res','compiled','gen','classes','dex']:
    shutil.rmtree(d,ignore_errors=True); os.makedirs(d)
packages=[]
for f in sorted(deps):
    path=f'deps2/{f}'
    if f.endswith('.jar'):
        shutil.copy(path,f'jars/{f}')
    else:
        z=zipfile.ZipFile(path)
        names=z.namelist()
        if 'classes.jar' in names:
            open(f'jars/{f[:-4]}.jar','wb').write(z.read('classes.jar'))
        # nested jars
        for n in names:
            if n.startswith('libs/') and n.endswith('.jar'):
                open(f'jars/{f[:-4]}-{os.path.basename(n)}','wb').write(z.read(n))
        if any(n.startswith('res/') for n in names):
            dest=f'res/{f[:-4]}'
            for n in names:
                if n.startswith('res/') and not n.endswith('/'):
                    p=os.path.join(dest,n[4:]); os.makedirs(os.path.dirname(p),exist_ok=True)
                    open(p,'wb').write(z.read(n))
        if 'AndroidManifest.xml' in names:
            man=z.read('AndroidManifest.xml').decode('utf-8','ignore')
            m=re.search(r'package="([^"]+)"',man)
            if m: packages.append(m.group(1))
print('packages',packages)
# compile resources
flats=[]
app_res=os.path.expanduser('~/workspace/satoufi-iptv/app/src/main/res')
for src in [app_res]+sorted(glob.glob('res/*')):
    out=f'compiled/{os.path.basename(src)}.zip'
    run([AAPT2,'compile','--dir',src,'-o',out])
    flats.append(out)

# --- merge library manifests (providers/receivers/services/meta-data/permissions) ---
import xml.etree.ElementTree as ET
ANDROID='http://schemas.android.com/apk/res/android'
ET.register_namespace('android',ANDROID)
app_man_path=os.path.expanduser('~/workspace/satoufi-iptv/app/src/main/AndroidManifest.xml')
tree=ET.parse(app_man_path); mroot=tree.getroot()
mapp=mroot.find('application')
existing=set()
for el in mapp:
    existing.add((el.tag, el.get(f'{{{ANDROID}}}name')))
perms={('uses-permission',el.get(f'{{{ANDROID}}}name')) for el in mroot.findall('uses-permission')}
merged_count=0
for f in sorted(deps):
    if not f.endswith('.aar'): continue
    z=zipfile.ZipFile(f'deps2/{f}')
    if 'AndroidManifest.xml' not in z.namelist(): continue
    try: lroot=ET.fromstring(z.read('AndroidManifest.xml'))
    except Exception as e: print('manifest parse fail',f,e); continue
    for el in lroot.findall('uses-permission')+lroot.findall('permission'):
        n=el.get(f'{{{ANDROID}}}name')
        if n: n=n.replace('${applicationId}','com.satoufi.iptv'); el.set(f'{{{ANDROID}}}name',n)
        if n and (el.tag,n) not in perms:
            perms.add((el.tag,n)); mroot.insert(0,el); merged_count+=1
    lapp=lroot.find('application')
    if lapp is None: continue
    for el in list(lapp):
        if el.tag in ('activity','activity-alias'): continue
        key=(el.tag, el.get(f'{{{ANDROID}}}name'))
        if key in existing:
            # merge meta-data children (e.g. multiple androidx.startup initializers)
            for child in list(el):
                if child.tag=='meta-data':
                    for target in mapp:
                        if (target.tag,target.get(f'{{{ANDROID}}}name'))==key:
                            names={c.get(f'{{{ANDROID}}}name') for c in target}
                            if child.get(f'{{{ANDROID}}}name') not in names:
                                target.append(child); merged_count+=1
            continue
        existing.add(key)
        # resolve placeholders
        for node in el.iter():
            for k,v in list(node.attrib.items()):
                if '${applicationId}' in v:
                    node.set(k,v.replace('${applicationId}','com.satoufi.iptv'))
        mapp.append(el); merged_count+=1
tree.write('merged-manifest.xml',encoding='utf-8',xml_declaration=True)
print('manifest entries merged',merged_count)

# link
extra=':'.join(sorted(set(packages)))
run([AAPT2,'link','-o','base.apk','-I',ANDROID_JAR,
     '--manifest','merged-manifest.xml',
     '--java','gen','--extra-packages',extra,
     '--min-sdk-version','23','--target-sdk-version','34',
     '--version-code','21','--version-name','2.1',
     '--auto-add-overlay']+flats)
print('linked base.apk',os.path.getsize('base.apk'))
# compile R.java
rjava=glob.glob('gen/**/*.java',recursive=True)
print('R files',len(rjava))
run([JAVAC,'-source','8','-target','8','-cp',ANDROID_JAR,'-d','classes']+rjava)
# kotlin compile
jars=sorted(glob.glob('jars/*.jar'))
cp=':'.join([ANDROID_JAR,'classes']+jars)
srcs=glob.glob(os.path.expanduser('~/workspace/satoufi-iptv/app/src/main/java/**/*.kt'),recursive=True)
print('kt srcs',srcs)
run([JAVA,'-Xmx1200m','-cp','kotlin-compiler-embeddable.jar:deps2/org.jetbrains.kotlin-kotlin-stdlib-2.0.20.jar:deps2/org.jetbrains.kotlinx-kotlinx-coroutines-core-jvm-1.7.3.jar:trove.jar:annotations.jar',
     'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
     '-cp',cp,'-d','classes','-jvm-target','1.8','-no-stdlib','-no-reflect',
     '-Xplugin=compose-plugin.jar']+srcs)
print('kotlin ok')
# dex
alljars=jars
with zipfile.ZipFile('app-classes.jar','w') as z:
    for root,dirs,files in os.walk('classes'):
        for fn in files:
            p=os.path.join(root,fn); z.write(p,os.path.relpath(p,'classes'))
seen=set(); dup=0
with zipfile.ZipFile('merged.jar','w',zipfile.ZIP_DEFLATED) as out:
    dupsrc={}
    for jf in ['app-classes.jar']+sorted(alljars):
        z=zipfile.ZipFile(jf)
        for n in z.namelist():
            if n.endswith('/') or n in seen:
                if n in seen and n.endswith('.class'):
                    dup+=1; dupsrc.setdefault(n,[]).append(jf)
                continue
            if n.startswith('META-INF/') and not n.endswith('.kotlin_module'): continue
            seen.add(n); out.writestr(n,z.read(n))
print('merged classes',len(seen),'dup classes skipped',dup)
for n,srcs in list(dupsrc.items())[:40]: print('DUP',n,srcs)
run([D8,'--release','--min-api','23','--lib',ANDROID_JAR,'--output','dex','merged.jar'])
print('dex',os.listdir('dex'))
# package
shutil.copy('base.apk','unsigned.apk')
with zipfile.ZipFile('unsigned.apk','a',zipfile.ZIP_DEFLATED) as z:
    for f in sorted(os.listdir('dex')):
        z.write(f'dex/{f}',f)
run([ZIPALIGN,'-f','4','unsigned.apk','aligned.apk'])
if not os.path.exists('release.keystore'):
    run([KEYTOOL,'-genkeypair','-keystore','release.keystore','-alias','satoufi',
         '-keyalg','RSA','-keysize','2048','-validity','10000',
         '-storepass','satoufi123','-keypass','satoufi123',
         '-dname','CN=Satoufi IPTV, O=Satoufi, C=SA'])
out=os.path.expanduser('~/workspace/your_files/satoufi-iptv/satoufi-iptv.apk')
os.makedirs(os.path.dirname(out),exist_ok=True)
run([APKSIGNER,'sign','--ks','release.keystore','--ks-pass','pass:satoufi123',
     '--key-pass','pass:satoufi123','--out',out,'aligned.apk'])
print('APK',out,os.path.getsize(out))
