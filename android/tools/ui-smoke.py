"""Run against the explicitly selected Android emulator; never sends SMS."""
import os
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

SERIAL = os.environ.get('ANDROID_SERIAL', 'emulator-5554')

def adb(*args):
    return subprocess.check_output(['adb', '-s', SERIAL, *args]).decode('utf-8', errors='replace')

def snapshot():
    adb('shell', 'uiautomator', 'dump', '/sdcard/bunny-smoke.xml')
    return ET.fromstring(adb('shell', 'cat', '/sdcard/bunny-smoke.xml'))

def texts(tree):
    return [n.get('text') for n in tree.iter('node') if n.get('text')]

def tap(label, prefix=False):
    tree = snapshot()
    for node in tree.iter('node'):
        value = node.get('text', '')
        if (value.startswith(label) if prefix else value == label):
            x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.get('bounds')))
            adb('shell', 'input', 'tap', str((x1+x2)//2), str((y1+y2)//2))
            return
    raise AssertionError(f'Missing {label}: {texts(tree)}')

def loaded():
    for _ in range(8):
        tree = snapshot()
        if not any('正在加载' in x for x in texts(tree)):
            return tree
        time.sleep(1)
    raise AssertionError('Network request did not settle')

adb('shell', 'am', 'force-stop', 'net.bunnyu.android')
adb('shell', 'am', 'start', '-W', '-n', 'net.bunnyu.android/.MainActivity')
time.sleep(1)
if '首次使用设置' in texts(snapshot()):
    tap('稍后设置')
tap('推荐作品', True)
tree = loaded()
print('Recommendations:', texts(tree))
assert any('已加载' in x for x in texts(tree)), 'Live recommendation request failed'
rows = [n for n in tree.iter('node') if n.get('resource-id') == 'android:id/text1']
assert rows
tap(rows[0].get('text'))
tree = loaded()
print('Albums:', texts(tree)[:8])
rows = [n for n in tree.iter('node') if n.get('resource-id') == 'android:id/text1']
assert rows
tap(rows[0].get('text'))
tree = loaded()
print('Chapters:', texts(tree)[:8])
assert any('已加载' in x for x in texts(tree)), 'Live chapter request failed'
playable = [n for n in tree.iter('node') if n.get('resource-id') == 'android:id/text1' and '可播放' in n.get('text', '')]
if playable:
    tap(playable[0].get('text'))
    tap('播放')
    for _ in range(15):
        state = adb('shell', 'dumpsys', 'media_session')
        if re.search(r'state=(?:PLAYING\()?3', state):
            break
        time.sleep(1)
    assert re.search(r'state=(?:PLAYING\()?3', state), 'Live audio did not reach playing state'
    tap('暂停')
    print('PASS: live audio reaches PLAYING and pauses')
adb('shell', 'input', 'keyevent', '4')
assert '已返回' in ' '.join(texts(snapshot()))
tap('搜索')
tap('搜索作品')
assert '请输入搜索关键词。' in texts(snapshot())
tap('我的')
tap('验证码登录', True)
tap('登录')
assert '请输入 11 位手机号。' in texts(snapshot())
tap('取消')
print('PASS: live recommendations/albums/chapters, Back, empty search, login validation')
