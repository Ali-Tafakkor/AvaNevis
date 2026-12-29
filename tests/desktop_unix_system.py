"""Browser microphone coverage on disposable runners using only a synthetic WebAudio source.
Replace only device discovery and getUserMedia. Use the real browser recorder, the
release's native speech engine, and the normal export, naming and restart paths.
"""
from pathlib import Path
import hashlib,io,json,os,re,shlex,subprocess,sys,tempfile,time,wave
assert __debug__ and sys.platform in ('darwin','linux')
assert os.getenv('RUNNER_ENVIRONMENT')=='github-hosted' and os.getenv('GITHUB_ACTIONS')=='true'
assert os.getenv('GITHUB_REPOSITORY')=='Ali-Tafakkor/AvaNevis' and os.getenv('GITHUB_REF','').startswith('refs/heads/qa/unix-3.0.0')
base=Path(os.environ['RUNNER_TEMP']).resolve()
area=base/'desktop-ux'
home=area/'خانه موقت'
mac=sys.platform=='darwin'
profile=home/('Library/Application Support/AvaNevis Pilot' if mac else '.local/share/avanevis-pilot')
endpoint=profile/'endpoint'
def endpoint_pair():
    address,token=endpoint.read_text('ascii').splitlines()
    assert re.fullmatch(r'http://127\.0\.0\.1:\d{1,5}',address)
    assert re.fullmatch(r'[a-f0-9]{64}',token)
    return address,token
def opener():
    # The configured BROWSER handler checks the launch URL without logging or saving it.
    address,token=endpoint_pair()
    assert len(sys.argv)==3 and sys.argv[2]==address+'/open?key='+token
    assert os.environ['ATTEMPT'] in ('first','second','reopened')
    (area/os.environ['ATTEMPT']).write_text('ok')
if sys.argv[1:2]==['notify']:
    try:opener()
    except Exception:sys.exit(1)
    sys.exit(0)
assert len(sys.argv)==1
import httpx
root=Path(__file__).resolve().parents[1]
clip=base/'samples/fa.wav'
assert clip.is_file() and clip.read_bytes()[:4]==b'RIFF'
def wait(check,limit=60):
    deadline=time.monotonic()+limit
    while time.monotonic()<deadline:
        answer=check()
        if answer:return answer
        time.sleep(.2)
    raise AssertionError('Condition not reached at line '+str(sys._getframe(1).f_lineno))
def req(c,method,uri,**kwargs):
    r=c.request(method,uri,**kwargs)
    assert r.is_success,(method,uri,r.status_code)
    return r
def launch(command,attempt):
    # No --profile, --no-browser, or XDG_DATA_HOME. Home is private to the disposable test.
    env=dict(os.environ,HOME=str(home),BROWSER=shlex.join([sys.executable,'-B',str(Path(__file__).resolve()),'notify','%s']),ATTEMPT=attempt)
    for k in ('WHISPER_PRODUCT_HOME','XDG_DATA_HOME'):env.pop(k,None)
    log=(area/('private-'+attempt+'.txt')).open('wb')
    proc=subprocess.Popen(command,env=env,stdout=log,stderr=subprocess.STDOUT)
    def ready():
        if (area/attempt).exists():return True
        assert proc.poll() is None,('launcher stopped',attempt,proc.returncode)
    wait(ready,70)
    log.close()
    return proc
def boot(command,attempt):
    proc=launch(command,attempt)
    address,key=endpoint_pair()
    assert endpoint.stat().st_mode&0o777==0o600 and profile.stat().st_mode&0o777==0o700
    client=httpx.Client(base_url=address,trust_env=False,follow_redirects=True,timeout=60)
    req(client,'GET','/open',params={'key':key})
    system=req(client,'GET','/api/system').json()
    assert system['version']=='3.0.0'
    return proc,client,address+'/open?key='+key
def finish(proc,c):
    req(c,'POST','/api/exit',json={'confirmed':True})
    assert proc.wait(timeout=45)==0
    assert not endpoint.exists()
    c.close()
def seeded(c):
    model='tinyasr-en-fa'
    req(c,'POST','/api/setup',params={'key':model,'source':'online'})
    def ready():
        state=req(c,'GET','/api/setup').json()
        assert state['state']!='error','model preparation failed'
        return state['state']=='ready'
    wait(ready,420)
    data=req(c,'POST','/api/batches',data={'language':'fa','model':model},files={'files':('گفتار تمرینی.wav',clip.read_bytes(),'audio/wav')}).json()
    route='/api/jobs/'+data['jobs'][0]['id']
    def final():
        row=req(c,'GET',route).json()
        assert row['status'] not in ('failed','cancelled','interrupted')
        return row if row['status']=='completed' and row.get('history_saved_at') else None
    row=wait(final,150)
    assert row['transcript'].strip() and row['inference_backend']=='native' and row['inference_device']=='cpu'
    req(c,'PUT','/api/history/'+row['id']+'/title',json={'title':'آزمون رایانه'})
    print('PASS native CPU file through the installed launcher and default profile',flush=True)
    return route,row['transcript']
def browser_live(c,url,route):
    from selenium.webdriver.support.ui import Select
    import shutil
    from selenium import webdriver
    from selenium.webdriver.safari.service import Service
    from selenium.webdriver.common.by import By
    from selenium.webdriver.common.keys import Keys
    from selenium.webdriver.support.ui import WebDriverWait
    from selenium.webdriver.support import expected_conditions as EC
    os.environ['SE_AVOID_STATS']='true'
    if mac:
        driver=webdriver.Safari(service=Service(executable_path='/usr/bin/safaridriver'))
    else:
        from selenium.webdriver.firefox.service import Service as GeckoService
        driver=webdriver.Firefox(service=GeckoService(executable_path=shutil.which('geckodriver')))
    js=driver.execute_script
    records=[]
    try:
        version=driver.capabilities['browserVersion']
        print(driver.capabilities['browserName'],version,'ready',flush=True)
        driver.set_page_load_timeout(55)
        def write_value(element,desired,reason):
            element.click()
            driver.execute_script('arguments[0].focus(); arguments[0].select()',element)
            try:element.send_keys(desired)
            except Exception as err:print(reason,'send_keys',type(err).__name__,flush=True)
            value=element.get_property('value')
            print(reason,'direct value matches',value==desired,'actual length',len(value),
                  'input length',len(desired),flush=True)
            if value==desired:return 'keys'
            # Text supplied by the test. Use Safari's own insertion path separately.
            inserted=driver.execute_script("arguments[0].focus(); arguments[0].select(); return document.execCommand('insertText',false,arguments[1]);",element,desired)
            value=element.get_property('value')
            print(reason,'Safari insertText',inserted,value==desired,flush=True)
            if value==desired:return 'insertText'
            if reason.startswith('control'):return 'unsupported'
            raise AssertionError('Safari did not insert the requested test text')
        driver.get(url)
        until=WebDriverWait(driver,35).until
        def visible(q):return until(EC.visibility_of_element_located((By.CSS_SELECTOR,q)))
        def gone(q):until(EC.invisibility_of_element_located((By.CSS_SELECTOR,q)))
        def click(q):until(EC.element_to_be_clickable((By.CSS_SELECTOR,q))).click()
        def optional(q):
            for element in driver.find_elements(By.CSS_SELECTOR,q):
                if element.is_displayed():element.click();return True
        assert visible('html').get_attribute('dir')=='rtl'
        optional('#whats-new[open] button[type=submit]')
        assert visible('#permissions-dialog').get_attribute('data-platform')==('macos' if mac else 'linux')
        assert js("""const media = new EventTarget();
const qa = window.qaInput = {
  error: "NotAllowedError",
  devices: ["qa-red", "qa-blue"],
  stream: null, channel: null, ctx: null,
  probe: [], record: [], events: 0, faults: [],
};
window.addEventListener("error", event => qa.faults.push(event.error?.name || "error"));
window.addEventListener("unhandledrejection", () => qa.faults.push("rejection"));
const clip = fetch(arguments[0]+"/media",{cache:"no-store"}).then(response => {
  if (!response.ok) throw Error("Input unavailable");
  return response.arrayBuffer();
});
document.querySelector("#permissions-probe").addEventListener("click", () => {
  if (qa.ctx) return;
  const Audio = window.AudioContext || window.webkitAudioContext;
  qa.ctx = new Audio();
  qa.ctx.resume().catch(()=>qa.faults.push("start"));
  qa.decoded = clip.then(bytes => qa.ctx.decodeAudioData(bytes));
}, {once:true, capture:true});
media.enumerateDevices = async () => {
  const values = qa.devices.map(id => ({kind:"audioinput", deviceId:id, label:"Speech "+id}));
  if (qa.delay) {
    const delay = qa.delay;
    qa.delay = 0;
    await new Promise(resolve=>setTimeout(resolve,delay));
  }
  return values;
};
media.getUserMedia = async constraints => {
  if (!constraints.audio || constraints.video) throw Error("Unexpected request");
  if (qa.error) throw new DOMException("Test condition",qa.error);
  await qa.ctx.resume();
  const buffer = await qa.decoded;
  const port = qa.ctx.createMediaStreamDestination();
  if (constraints.audio === true) {
    qa.probe.push(port.stream.getAudioTracks()[0]);
    return port.stream;
  }
  const exact = constraints.audio.deviceId?.exact;
  if (!qa.devices.includes(exact) || constraints.audio.channelCount !== 1) {
    qa.faults.push("constraint");
    throw new DOMException("Missing device","NotFoundError");
  }
  const play = qa.ctx.createBufferSource();
  play.buffer = buffer;
  play.loop = true;
  play.connect(port);
  play.start();
  qa.channel = play;
  qa.stream = port.stream;
  qa.record.push(exact);
  return port.stream;
};
qa.remove = (id) => {
  if (qa.stream.getAudioTracks()[0].readyState !== "live") throw Error("No running input");
  qa.devices = qa.devices.filter(value=>value!==id);
  media.dispatchEvent(new Event("devicechange"));
};
qa.race = () => {
  // A stale event enumerates the wrong device and resolves after a fresh event.
  const current = qa.devices;
  qa.devices = ["qa-transient"];
  qa.delay = 420;
  media.dispatchEvent(new Event("devicechange"));
  qa.devices = current;
  media.dispatchEvent(new Event("devicechange"));
};
media.addEventListener("devicechange",()=>{qa.events++;});
qa.media=media;
Object.defineProperty(navigator,"mediaDevices",{configurable:true,value:media});
return navigator.mediaDevices===media;""",route)
        def pending():
            answer=req(c,'GET','/api/reports/pending?alert=1').json()
            assert not answer['alert'], 'Unexpected automatic report'
            assert not js("return document.getElementById('fault-report').open;")
            other=[item for item in answer['items'] if not item.get('microphone')]
            for item in other:
                scope,phase,code,status=event(item['id'])
                assert scope=='update' and phase=='update' and code in ('http_status','network','network_error','connection_error','timeout'), 'Unrelated application fault'
                if code=='http_status':assert status in (403,429,500,502,503,504), 'Unexpected update response'
            kinds={item['microphone'] for item in answer['items'] if item.get('microphone')}
            assert kinds.issubset({'permission_denied','device_busy','device_missing'})
            return kinds
        cache={}
        def event(identity):
            if identity not in cache:
                doc=req(c,'GET','/api/reports/'+identity).json()['report']
                reason=next(s for s in doc['errors'] if s['id']==identity)
                cache[identity]=tuple(reason.get(k) for k in ('area','phase','code','http_status'))
                print('Independent event',cache[identity],flush=True)
            return cache[identity]
        def states():
            return sorted([(i['code'],i['phase'],i.get('microphone','none')) for i in req(c,'GET','/api/reports/pending').json()['items']])
        print('Starting conditions',states(),flush=True)
        for expected in ('denied','granted'):
            if expected=='granted':js("window.qaInput.error=null;")
            click('#permissions-probe')
            wait(lambda: req(c,'GET','/api/permissions').json().get('microphone')==expected,18)
            wait(lambda:js("return !document.querySelector('#permissions-probe').disabled"),10)
            print('Observed permission',expected,states(),flush=True)
        assert js("return qaInput.probe.length===1 && qaInput.probe[0].readyState==='ended';")
        print('PASS synthetic refusal, grant, probe cleanup at',js("return qaInput.ctx.sampleRate;"),'Hz',flush=True)
        click('#permissions-done')
        gone('#permissions-dialog')
        optional('#update-toast-close')
        for name in ('red','blue'):
            optional('#update-toast-close')
            if not optional('#new-job'):click('#open-conversion')
            click('#open-live')
            Select(visible('#live-model')).select_by_value('tinyasr-en-fa')
            if name=='red':
                js("qaInput.error='NotReadableError'")
                click('#live-model-next')
                wait(lambda:'در دسترس' in visible('#live-status').text)
                assert not js("return !document.getElementById('live-device-controls').hidden")
                js("qaInput.error=null")
                print('PASS device busy, can retry selection',flush=True)
            click('#live-model-next')
            devices=Select(visible('#live-device'))
            assert [option.get_attribute('value') for option in devices.options]==(['qa-red','qa-blue'] if name=='red' else ['qa-blue'])
            devices.select_by_value('qa-'+name)
            assert js("return qaInput.probe.every(track=>track.readyState==='ended');")
            click('#live-start')
            visible('#live-recording')
            assert js("return qaInput.record[qaInput.record.length-1]")=='qa-'+name
            wait(lambda:js("return document.querySelector('#live-meter').classList.contains('has-signal')"),20)
            assert visible('#live-text').text.strip()
            print('PASS real browser audio worklet, level and text',name,flush=True)
            if name=='red':
                js("qaInput.remove('qa-red');")
                visible('#result-name-dialog')
                assert js("return qaInput.events===1 && qaInput.stream.getAudioTracks()[0].readyState==='ended';")
                print('PASS exact source removed while the track was live, stopped automatically',flush=True)
            else:
                js("qaInput.race();")
                time.sleep(1.2)
                assert js("return qaInput.events===3 && qaInput.stream.getAudioTracks()[0].readyState==='live';")
                visible('#live-recording')
                click('#live-pause')
                wait(lambda:'توقف موقت' in visible('#live-signal').text)
                assert 'ادامه' in visible('#live-pause').text
                time.sleep(.8)
                click('#live-pause')
                wait(lambda:js("return document.querySelector('#live-meter').classList.contains('has-signal')"),20)
                time.sleep(1.7)
                click('#live-finish')
                visible('#result-name-dialog')
                print('PASS stale device enumeration ignored, pause, resume and finish',flush=True)
            js("qaInput.channel.stop();qaInput.channel.disconnect();")
            assert js("return qaInput.stream.getAudioTracks().every(track=>track.readyState==='ended');")
            title='ضبط آزمایشی '+name
            write_value(visible('#result-name-input'),title,'recording title')
            click('#result-name-form button[type=submit]')
            gone('#result-name-dialog')
            visible('#workspaces #result-card')
            wait(lambda:req(c,'GET','/api/history').json()[0]['title']==title,12)
            row=req(c,'GET','/api/history').json()[0]
            key='/api/jobs/'+row['id']
            text=req(c,'GET',key).json()['transcript']
            assert text.strip()
            raw=req(c,'GET',key+'/media').content
            with wave.open(io.BytesIO(raw)) as w:
                assert (w.getframerate(),w.getnchannels(),w.getsampwidth())==(16000,1,2)
                assert w.getnframes()>8000 and any(w.readframes(w.getnframes()))
                print('PASS saved recording',name,w.getnframes(),'samples, text and title',flush=True)
            records.append((key,text,hashlib.sha256(raw).digest()))
            wait(lambda:pending()=={'permission_denied','device_missing','device_busy'},10)
        assert js("return qaInput.record;")==['qa-red','qa-blue']
        assert js("return qaInput.faults;")==[]
        js("qaInput.ctx.close();")
        print('PASS no recording alert or script errors',flush=True)
        return records
    except Exception:
        try:
            print('Browser state (no URLs or text)',js("""
              const active=q=>Array.from(document.querySelectorAll(q)).filter(el=>el.getClientRects().length).map(el=>el.id);
              const x=window.qaInput||{};
              return [active('dialog[open]'),active('[id^=live-]'),x.ctx?.state||'none',
                  x.record||[],x.faults||[],x.events||0,document.visibilityState];"""),flush=True)
            print('Event categories',[event(i['id']) for i in req(c,'GET','/api/reports/pending').json()['items']],flush=True)
            print('Diagnostics',states(),req(c,'GET','/api/permissions').json().get('microphone'),flush=True)
            print('Audio source',js("""const x=window.qaInput||{};
              return [x.probe?.length||0,x.ctx?.sampleRate||0,
                  !!(navigator.mediaDevices && navigator.mediaDevices===x.media),
                  document.querySelector('#live-model').value,document.querySelector('#live-device').value?.startsWith('qa-')];"""),flush=True)
        except Exception:pass
        raise
    finally:driver.quit()
def close_app(proc,c):
    if sys.exc_info()[0] is None:
        finish(proc,c)
        return
    try:finish(proc,c)
    except Exception:
        if proc.poll() is None:proc.terminate()
        c.close()
def check_deployment(bundle):
    import collections,platform,plistlib
    from packaging.version import Version
    arch=platform.machine()
    assert arch in ('x86_64','arm64')
    print('Native deployment',arch,platform.mac_ver()[0],flush=True)
    with (bundle/'Contents/Info.plist').open('rb') as f:info=plistlib.load(f)
    assert info['CFBundleVersion']==info['CFBundleShortVersionString']=='3.0.0'
    assert info['LSMinimumSystemVersion']=='14.0' and info['CFBundleExecutable']=='AvaNevis'
    subprocess.run(['/usr/bin/codesign','--verify','--deep','--strict',str(bundle)],check=True,timeout=140)
    # Inspect the slice used at runtime. The SDK and minimum deployment version
    # are distinct values. Only the latter is compared with the support claim.
    targets=collections.Counter()
    errors=[]
    magic={bytes.fromhex(x) for x in ('feedface','feedfacf','cafebabe','cafebabf')}
    magic.update([b[::-1] for b in magic])
    for path in sorted(bundle.rglob('*')):
        if path.is_symlink() or not path.is_file():continue
        with path.open('rb') as fp:
            if fp.read(4) not in magic:continue
        proc=subprocess.run(['/usr/bin/otool','-arch',arch,'-l',str(path)],capture_output=True,timeout=35)
        output=proc.stdout.decode('utf-8','replace')
        commands=output.split('Load command ')
        found=[]
        for command in commands[1:]:
            if re.search(r'^\s*cmd LC_BUILD_VERSION\s*$',command,re.M):
                target=re.search(r'^\s*minos ([0-9.]+)\s*$',command,re.M)
            elif re.search(r'^\s*cmd LC_VERSION_MIN_MACOSX\s*$',command,re.M):
                target=re.search(r'^\s*version ([0-9.]+)\s*$',command,re.M)
            else:continue
            if target:found.append(target.group(1))
        if proc.returncode or len(found)!=1:
            errors.append((path.name,'unexpected load commands',proc.returncode,len(found)))
            continue
        targets[found[0]]+=1
        if Version(found[0])>Version(info['LSMinimumSystemVersion']):
            errors.append((path.name,'requires newer system',found[0]))
    print('Deployment targets',sum(targets.values()),sorted(targets.items()),flush=True)
    if errors:print('Deployment concerns',len(errors),errors[:15],flush=True)
    assert sum(targets.values())>40 and not errors,'Mach-O deployment targets require review'
    print('PASS Mach-O architecture slice, versions, minimum deployment target and bundle signature',flush=True)
def run():
    assert not area.exists()
    home.mkdir(parents=True)
    assert area.resolve()==area and not endpoint.exists()
    if mac:
        sys.path.insert(0,str(root/'packaging'))
        from macos.build import copy_test_app
        folder=home/'Applications'
        folder.mkdir()
        bundle=folder/'AvaNevis Pilot.app'
        copy_test_app(base/'release'/os.environ['PACKAGE'],bundle)
        check_deployment(bundle)
        command=[str(bundle/'Contents/MacOS/AvaNevis')]
    else:command=['avanevis-pilot']
    first,c,url=boot(command,'first')
    try:
        pair=endpoint_pair()
        second=launch(command,'second')
        assert second.wait(timeout=45)==0 and first.poll() is None and endpoint_pair()==pair
        print('PASS native launcher, normal profile under Persian HOME, browser handoff and second launch',flush=True)
        route,text=seeded(c)
        records=browser_live(c,url,route)
        records.append((route,text,hashlib.sha256(clip.read_bytes()).digest()))
    finally:close_app(first,c)
    reopened,c,url=boot(command,'reopened')
    try:
        assert endpoint_pair()[1]!=pair[1]
        assert len(req(c,'GET','/api/history').json())==len(records)
        for route,text,digest in records:
            assert req(c,'GET',route).json()['transcript']==text
            assert hashlib.sha256(req(c,'GET',route+'/media').content).digest()==digest
        print('PASS history, transcript and exact original media on reopen',len(records),flush=True)
    finally:close_app(reopened,c)
if __name__=='__main__':
    try:run()
    except Exception as e:
        # Keep browser URLs, test audio and all launch data off the public log.
        import traceback
        for frame in traceback.extract_tb(e.__traceback__):
            print(Path(frame.filename).name,frame.lineno,frame.name)
        print('QA failure',type(e).__name__)
        if isinstance(e,AssertionError) and len(str(e))<=120 and not re.search(r'[a-zA-Z0-9]{28,}|://',str(e)):print(str(e))
        sys.exit(1)
