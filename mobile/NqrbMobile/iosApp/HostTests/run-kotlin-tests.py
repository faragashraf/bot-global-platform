"""Offline supplemental JVM harness; native framework/NSUserDefaults tests need the parent Gradle run."""
from pathlib import Path
import subprocess,os,tempfile,argparse
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--suite',choices=['native','shared','common'],help='Rerun only the invalidated suite')
args=parser.parse_args()
repo=Path(__file__).resolve().parents[4]
cache=Path.home()/'.gradle/caches/modules-2/files-2.1'
def jar(group,name,version): return next((cache/group/name/version).rglob('*.jar'))
kotlin='org.jetbrains.kotlin'; kx='org.jetbrains.kotlinx'
compiler=jar(kotlin,'kotlin-compiler-embeddable','2.4.10')
stdlib=jar(kotlin,'kotlin-stdlib','2.4.10')
coroutines=jar(kx,'kotlinx-coroutines-core-jvm','1.11.0')
annotations=jar('org.jetbrains','annotations','13.0')
bootstrap=[compiler,stdlib,coroutines,annotations,jar(kotlin,'kotlin-script-runtime','2.4.10'),jar(kotlin,'kotlin-reflect','1.6.10')]
deps=[stdlib,coroutines,annotations,jar(kx,'kotlinx-coroutines-test-jvm','1.11.0'),jar(kx,'kotlinx-serialization-json-jvm','1.11.0'),jar(kx,'kotlinx-serialization-core-jvm','1.11.0'),jar(kotlin,'kotlin-test','2.4.10'),jar(kotlin,'kotlin-test-junit','2.4.10'),jar('junit','junit','4.13.2'),jar('org.hamcrest','hamcrest-core','1.3'),repo/'mobile/shared/build/libs/shared-jvm.jar']
# Ktor is needed to load gateway declarations; use only already cached jars.
deps += [jar('org.slf4j','slf4j-api','2.0.18'),jar(kx,'kotlinx-io-core-jvm','0.9.0'),jar(kx,'kotlinx-io-bytestring-jvm','0.9.0')]
for p in (cache/'io.ktor').glob('*/*/'): deps.extend(p.rglob('*.jar'))
# Keep native tests isolated from shared test sources, exactly as KMP source-set visibility requires.
native=[repo/'mobile/NqrbMobile/composeApp/src/iosMain/kotlin/com/botglobal/nqrb/app'/p for p in ['NqrbIosNativeAuth.kt','NqrbIosNativeCalling.kt','NqrbIosNativeChat.kt','NqrbIosVoipCalling.kt']]
native+=list((repo/'mobile/NqrbMobile/composeApp/src/iosTest/kotlin/com/botglobal/nqrb/app').glob('*.kt'))
native=[p for p in native if p.name != 'NqrbIosNativeAuthTests.kt']
shared=[]
for area in ['chat','calling','voice']:
 shared+=list((repo/'mobile/shared/src/commonTest/kotlin/com/botglobal/mobile/platform'/area).glob('*.kt'))
# Compile changed production state, not the older state class in the existing desktop artifact.
desktop=repo/'mobile/NqrbMobile/composeApp/build/libs/composeApp-desktop.jar'
deps.append(desktop)
for artifact in ['ui-graphics-desktop','ui-geometry-desktop','ui-unit-desktop']:
 deps.append(jar('org.jetbrains.compose.ui',artifact,'1.11.1'))
# Compose 1.11.1 delegates its runtime to AndroidX 1.11.2. Loading the
# production NqrbApp top-level declarations needs the real runtime as well.
deps.append(jar('androidx.compose.runtime','runtime-desktop','1.11.2'))
deps.append(jar('androidx.compose.runtime','runtime-annotation-jvm','1.11.2'))
common=[repo/'mobile/NqrbMobile/composeApp/src/commonMain/kotlin/com/botglobal/nqrb/app/state/NqrbAppState.kt']
common+=list((repo/'mobile/NqrbMobile/composeApp/src/commonTest/kotlin').rglob('*.kt'))
out=Path(tempfile.mkdtemp(prefix='nqrb-kotlin-validation-',dir='/private/tmp'))
java='/Applications/Android Studio.app/Contents/jbr/Contents/Home/bin/java'
cp=os.pathsep.join(map(str,deps))
for name,sources in [('native',native),('shared',shared),('common',common)]:
 if args.suite and args.suite != name: continue
 target=out/(name+'.jar')
 cmd=[java,'-Xmx2g','-cp',os.pathsep.join(map(str,bootstrap)),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',cp,'-Xplugin='+str(jar(kotlin,'kotlin-serialization-compiler-plugin-embeddable','2.4.10')),'-Xfriend-paths='+str(repo/'mobile/shared/build/libs/shared-jvm.jar')+','+str(desktop),'-opt-in=kotlin.time.ExperimentalTime','-d',str(target)]+list(map(str,sources))
 result=subprocess.run(cmd,cwd=repo,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
 (out/(name+'-compile.log')).write_text(result.stdout);print(name,'Kotlin compile exit',result.returncode,'logs:',out,flush=True)
 if result.returncode: print(result.stdout[-12000:]);raise SystemExit(result.returncode)
 classes=[]
 for p in sources:
  import re
  package=re.search(r'^package (.+)',p.read_text(),re.M).group(1)
  for cls in re.findall(r'^class (\w+Tests)\b',p.read_text(),re.M): classes.append(package+'.'+cls)
 result=subprocess.run([java,'-cp',str(target)+os.pathsep+cp,'org.junit.runner.JUnitCore']+classes,cwd=repo,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
 (out/(name+'-test.log')).write_text(result.stdout);print(name,'JUnit exit',result.returncode);print(result.stdout[-16000:],flush=True)
 if result.returncode: raise SystemExit(result.returncode)
