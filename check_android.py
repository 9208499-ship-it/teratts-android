import itertools, re, subprocess, time
from xml.etree import ElementTree as ET

def shell(cmd):
    return subprocess.check_output(['adb','shell',cmd], text=True, timeout=22).strip()

count = itertools.count()
def ui():
    path = '/data/local/tmp/window%d.xml' % next(count)
    result = shell('uiautomator dump ' + path)
    if 'dumped' not in result:
        print(result)
        return None, {}
    root = ET.fromstring(shell('cat ' + path))
    labels = {n.get('text'):n.get('bounds') for n in root.iter('node') if n.get('text')}
    print(root.get('rotation'), list(labels)[:18])
    return root.get('rotation'), labels

def expect(prefixes, rotate=None, tap=False, attempts=5):
    for i in range(attempts):
        time.sleep(1.5)
        rotation, labels = ui()
        if rotate and rotate != rotation:
            continue
        for text, bounds in labels.items():
            if text.startswith(prefixes):
                if tap:
                    l,t,r,b=map(int,re.findall(r'\d+',bounds))
                    shell('input tap %d %d' % ((l+r)//2,(t+b)//2))
                return
    raise RuntimeError(prefixes)

component='ru.tolyos.teratts/com.brahmadeo.supertonic.tts.MainActivity'
title=('Which voice', 'Какой голос')
getsmall=('Download Tiny', 'Скачать «Малёк')
back=('Back to voice', 'Вернуться к выбору')
shell('cmd connectivity airplane-mode enable || settings put global airplane_mode_on 1')
shell('svc wifi disable')
shell('svc data disable')
time.sleep(3)
print("Offline",shell("settings get global airplane_mode_on"), shell("dumpsys connectivity | grep 'Active default network'"))
print(shell('am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n '+component))
expect(title)
expect(('Listen to Tera','Послушать «Tera'),tap=True)
expect(('Stop Tera','Остановить пример «Tera','Listen to Tera','Послушать «Tera'))
print('PASS offline launch')
shell('settings put system accelerometer_rotation 0')
shell('settings put system user_rotation 1')
expect(title,rotate='1')
shell('settings put system user_rotation 0')
expect(title,rotate='0')
print('PASS landscape and portrait')
expect(getsmall,tap=True)
expect(('Could not download','Не удалось скачать'),attempts=16)
expect(back,tap=True)
expect(title)
print('PASS offline error and return')
print(shell("am start -W -n org.example.booksender/.Send"))
expect(title)
print('PASS book held pending a choice')
shell('cmd connectivity airplane-mode disable')
shell('svc wifi enable')
shell('svc data enable')
time.sleep(9)
expect(('Download Tera','Скачать «Tera'),tap=True)
expect(back,tap=True)
expect(title)
print('PASS reselect while downloading')
expect(getsmall,tap=True)
for i in range(36):
    time.sleep(3)
    active=shell("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|mResumed' | head")
    if 'EbookOutlineActivity' in shell("dumpsys activity activities | grep teratts") or 'EbookOutlineActivity' in active or 'EbookOutlineActivity' in shell('dumpsys window | grep mCurrentFocus'):
        print('PASS pending book opened',active)
        ui()
        break
    if i%4==0:
        print(active)
        _,labels=ui()
        if any(s.startswith(('Could not download','Не удалось скачать')) for s in labels):
            raise RuntimeError('online download failed')
else:
    raise RuntimeError('book not opened')

