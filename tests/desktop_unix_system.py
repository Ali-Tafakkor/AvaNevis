"""The shipped Unix launchers, a real Safari session and a virtual PulseAudio input.
Only interactive, disposable hosted machines and the project's synthetic speech are used.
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
def safari(c,url,route,text):
    from selenium import webdriver
    from selenium.webdriver.safari.service import Service
    from selenium.webdriver.common.by import By
    from selenium.webdriver.common.keys import Keys
    from selenium.webdriver.support.ui import WebDriverWait
    from selenium.webdriver.support import expected_conditions as EC
    os.environ['SE_AVOID_STATS']='true'
    driver=webdriver.Safari(service=Service(executable_path='/usr/bin/safaridriver'))
    try:
        version=driver.capabilities['browserVersion']
        print('Native Safari',version,'ready',flush=True)
        driver.set_page_load_timeout(55)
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
        assert visible('#permissions-dialog').get_attribute('data-platform')=='macos'
        click('#permissions-later')
        gone('#permissions-dialog')
        optional('#update-toast-close')
        click('#open-history')
        assert 'آزمون رایانه' in visible('#history-list .history-title').text
        click('#history-list .history-title')
        editor=visible('#transcript')
        assert editor.get_property('value')==text
        print('PASS actual Safari RTL, access deferral and history',flush=True)
        editor.click()
        editor.send_keys(Keys.COMMAND,'a',Keys.NULL)
        length=len(editor.get_property('value'))
        a,b=editor.get_property('selectionStart'),editor.get_property('selectionEnd')
        print('Safari shortcut selection range',a,b,'length',length,
              'original intact',editor.get_property('value')==text,flush=True)
        if a!=0 or b!=length:
            editor.clear()
            assert editor.get_property('value')==''
        edited='آزمون ویرایش فارسی ۱۲۳ Safari'
        editor.send_keys(edited)
        value=editor.get_property('value')
        print('Direct input length',len(value),'matches',value==edited,flush=True)
        assert value, 'WebDriver provided no input'
        wait(lambda:req(c,'GET',route).json()['transcript']==value,20)
        assert req(c,'GET',route+'/download/md').content.decode().strip()==value.strip()
        if value!=edited:
            print('WebDriver delivered different characters. Testing ASCII typing and separate Persian insertion.',flush=True)
            editor.clear()
            editor.send_keys('Safari 42')
            assert editor.get_property('value')=='Safari 42'
            wait(lambda:req(c,'GET',route).json()['transcript']=='Safari 42',20)
            # Exercise Safari’s editor insertion path separately from WebDriver keyboard translation.
            assert driver.execute_script("arguments[0].focus(); arguments[0].select(); return document.execCommand('insertText',false,arguments[1]);",editor,edited)
            assert editor.get_property('value')==edited
        wait(lambda:req(c,'GET',route).json()['transcript']==edited,20)
        assert req(c,'GET',route+'/download/md').content.decode().strip()==edited
        driver.refresh()
        assert visible('#transcript').get_property('value')==edited
        print('PASS Safari edit, autosave, reload and Markdown',flush=True)
        optional('#update-toast-close')
        click('#open-conversion')
        click('.settings-button[data-open-models]')
        search=visible('#settings-search')
        search.send_keys('تیره')
        search.send_keys(Keys.ENTER)
        click('[data-theme-choice="dark"]')
        until(EC.presence_of_element_located((By.CSS_SELECTOR,'html[data-theme="dark"]')))
        wait(lambda:(profile/'appearance.json').is_file() and json.loads((profile/'appearance.json').read_bytes()).get('theme')=='dark')
        print('PASS Safari Persian settings search and theme persistence',flush=True)
        return edited
    finally:driver.quit()
def pulse(c,url):
    from playwright.sync_api import sync_playwright
    def pa(*args):
        return subprocess.check_output(['pactl',*args],text=True,timeout=12).strip()
    sink=pa('load-module','module-null-sink','sink_name=avstim','rate=48000')
    assert sink.isdecimal()
    mods={}
    for name in ('red','blue'):
        mods[name]=pa('load-module','module-remap-source','master=avstim.monitor','source_name=av'+name,
                     'source_properties=device.description=AvaNevis_'+name)
        assert mods[name].isdecimal()
    pa('set-default-source','avblue')
    def names():return {r.split()[1]:r.split()[0] for r in pa('list','short','sources').splitlines()}
    assert 'avred' in names() and 'avblue' in names()
    print('PASS two 48 kHz virtual inputs attached to an isolated PulseAudio sink',flush=True)
    records=[]
    with sync_playwright() as pw:
        browser=pw.chromium.launch(headless=False)
        try:
            ctx=browser.new_context()
            ctx.grant_permissions([])
            page=ctx.new_page()
            errors=[]
            page.on('pageerror',lambda e: errors.append(type(e).__name__))
            page.goto(url)
            if page.locator('#whats-new[open]').is_visible():page.locator('#whats-new button[type=submit]').click()
            page.locator('#permissions-dialog').wait_for()
            for expected_state in ('denied','granted'):
                if expected_state=='granted':ctx.grant_permissions(['microphone'])
                with page.expect_response(lambda r:r.url.endswith('/api/permissions') and r.request.method=='PUT') as state:
                    page.locator('#permissions-probe').click()
                assert state.value.ok
                assert state.value.json().get('microphone')==expected_state,(expected_state,state.value.json().get('microphone'))
                assert req(c,'GET','/api/permissions').json().get('microphone')==expected_state
            page.locator('#permissions-done').click()
            page.locator('#permissions-dialog').wait_for(state='hidden')
            print('PASS actual browser permission refusal, grant and second probe',flush=True)
            for name in ('red','blue'):
                page.locator('#update-toast-close').evaluate('element=>element.click()')
                if page.locator('#result-name-dialog').is_visible():page.locator('#result-name-default').click()
                print('Entering live page',name,'from',page.locator('[aria-pressed=true]:visible').evaluate_all('all=>all.map(x=>x.id)'),
                      'open dialogs',page.locator('dialog[open]').evaluate_all('all=>all.map(x=>x.id)'),flush=True)
                if page.locator('#new-job').is_visible():page.locator('#new-job').click()
                else:page.locator('#open-conversion').click()
                print('Live control',page.locator('#open-live').is_visible(),page.locator('#open-live').is_enabled(),flush=True)
                page.locator('#open-live').click()
                page.locator('#live-model').select_option('tinyasr-en-fa')
                page.locator('#live-model-next').click()
                device=page.locator('#live-device')
                device.wait_for()
                choices=device.locator('option').evaluate_all("o=>o.map(x=>[x.value,x.label])")
                exact=[v for v,label in choices if v not in ('default','communications','avanevis-default') and name in label.lower()]
                print('Input labels',len(choices),'red and blue visibility',[any(x in label for _,label in choices) for x in ('red','blue')],flush=True)
                assert len(exact)==1,('expected virtual input',name,len(choices),len(exact))
                device.select_option(exact[0])
                page.locator('#live-start').click()
                page.locator('#live-recording').wait_for()
                expected=names()['av'+name]
                def routed():return any(line.split()[1]==expected for line in pa('list','short','source-outputs').splitlines() if line.strip())
                wait(routed,12)
                with subprocess.Popen(['paplay','--device=avstim',str(clip)]) as player:
                    page.locator('#live-text').wait_for(timeout=40000)
                    assert page.locator('#live-text').inner_text().strip()
                    if name=='red':
                        pa('unload-module',mods[name])
                        wait(lambda:'avred' not in names(),10)
                        page.wait_for_timeout(5000)
                        if page.locator('#live-finish').is_visible() and page.locator('#live-finish').is_enabled():
                            print('Device removed. The audio service kept the stream open. User explicitly finished.',flush=True)
                            page.locator('#live-finish').click()
                        else:print('Device removed. The recorder finished without a stop command.',flush=True)
                    else:
                        page.locator('#live-pause').click()
                        page.get_by_text('میکروفون در حالت توقف موقت است.').wait_for()
                        page.locator('#live-pause').click()
                        page.wait_for_timeout(1400)
                        page.locator('#live-finish').click()
                    page.locator('#result-name-dialog').wait_for(timeout=45000)
                    title='ضبط آزمایشی '+name
                    page.locator('#result-name-input').fill(title)
                    page.locator('#result-name-form button[type=submit]').click()
                    page.locator('#result-name-dialog').wait_for(state='hidden')
                    page.locator('#workspaces #result-card').wait_for()
                    assert player.wait(timeout=45)==0
                row=req(c,'GET','/api/history').json()[0]
                assert row['title']==title
                key='/api/jobs/'+row['id']
                text=req(c,'GET',key).json()['transcript']
                assert text.strip()
                raw=req(c,'GET',key+'/media').content
                with wave.open(io.BytesIO(raw)) as w:
                    assert (w.getframerate(),w.getnchannels(),w.getsampwidth())==(16000,1,2)
                    assert w.getnframes()>16000 and any(w.readframes(w.getnframes()))
                    print('PASS',name,'source selected at OS level and recorded',w.getnframes(),'samples, text and title saved',flush=True)
                records.append((key,text,hashlib.sha256(raw).digest()))
            assert not errors,errors
        except Exception as e:
            if 'page' in locals() and not page.is_closed():
                print('Open dialogs',page.locator('dialog[open]').evaluate_all('all=>all.map(x=>x.id)'),flush=True)
                print('Visible live controls',page.locator('[id^=live-]:visible').evaluate_all('all=>all.map(x=>x.id)'),flush=True)
                print('State',page.locator('#live-status').count(),errors,flush=True)
            raise
        finally:browser.close()
    return records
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
        command=[str(bundle/'Contents/MacOS/AvaNevis')]
    else:command=['avanevis-pilot']
    first,c,url=boot(command,'first')
    try:
        pair=endpoint_pair()
        second=launch(command,'second')
        assert second.wait(timeout=45)==0 and first.poll() is None and endpoint_pair()==pair
        print('PASS native launcher, normal profile under Persian HOME, browser handoff and second launch',flush=True)
        route,text=seeded(c)
        if mac:
            text=safari(c,url,route,text)
            records=[]
        else:
            records=pulse(c,url)
        records.append((route,text,hashlib.sha256(clip.read_bytes()).digest()))
    finally:finish(first,c)
    reopened,c,url=boot(command,'reopened')
    try:
        assert endpoint_pair()[1]!=pair[1]
        assert len(req(c,'GET','/api/history').json())==len(records)
        for route,text,digest in records:
            assert req(c,'GET',route).json()['transcript']==text
            assert hashlib.sha256(req(c,'GET',route+'/media').content).digest()==digest
        print('PASS history, transcript and exact original media on reopen',len(records),flush=True)
    finally:finish(reopened,c)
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
