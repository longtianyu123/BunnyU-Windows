"""Run against the explicitly selected Android emulator; never sends SMS."""
import os
import re
import subprocess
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
            adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))
            return
    raise AssertionError(f'Missing {label}: {texts(tree)}')


def settle():
    for _ in range(15):
        tree = snapshot()
        cur = texts(tree)
        if '加载中…' not in cur and '正在加载全部章节…' not in cur:
            return tree
        time.sleep(1)
    raise AssertionError('Network request did not settle')


def dismiss_permissions():
    for _ in range(3):
        cur = texts(snapshot())
        if 'Allow' in cur:
            tap('Allow')
            time.sleep(0.8)
        elif '允许' in cur:
            tap('允许')
            time.sleep(0.8)
        elif '稍后' in cur:
            tap('稍后')
            time.sleep(0.8)
        else:
            break


adb('shell', 'am', 'force-stop', 'net.bunnyu.android')
adb('shell', 'am', 'start', '-W', '-n', 'net.bunnyu.android/.MainActivity')
time.sleep(1.5)
dismiss_permissions()

tree = settle()
home_texts = texts(tree)
print('Home:', home_texts)

nav_labels = {'推荐', '分类', '搜索', '我的', '刷新'}
sections = [t for t in home_texts if t not in nav_labels]
assert sections, f'No recommendation sections loaded: {home_texts}'

tap(sections[0])
time.sleep(0.8)
tree = settle()
album_texts = texts(tree)
albums = [t for t in album_texts if t not in {'‹ 返回', '刷新', sections[0]}]
assert albums, 'No albums in section'

tap(albums[0])
time.sleep(0.8)
tree = settle()
chapter_nodes = list(tree.iter('node'))
chapter_texts = texts(tree)
print('Chapters:', chapter_texts[:10])
assert '下载' in chapter_texts, 'Batch download entry must exist on album header'

# Verify Batch Download Selection page
tap('下载')
time.sleep(0.6)
batch_texts = texts(snapshot())
print('Batch select:', batch_texts[:10])
assert '选择下载章节' in batch_texts and '下载音质' in batch_texts
adb('shell', 'input', 'keyevent', '4')
time.sleep(0.6)

# Play first unlocked chapter
list_node = next((n for n in snapshot().iter('node') if n.get('class') == 'android.widget.ListView'), None)
assert list_node is not None
playable_title = None
for row in list_node:
    row_texts = [n.get('text') for n in row.iter('node') if n.get('text')]
    if row_texts and not any(x in row_texts for x in ('未解锁', 'VIP', 'SVIP', '付费')):
        playable_title = row_texts[0]
        break

if playable_title:
    tap(playable_title)
    state = ''
    for _ in range(15):
        state = adb('shell', 'dumpsys', 'media_session')
        if re.search(r'state=(?:PLAYING\()?3', state):
            break
        time.sleep(1)
    assert re.search(r'state=(?:PLAYING\()?3', state), 'Live audio did not reach playing state'
    tap('暂停')
    print('PASS: Queue playback & mini-player pause verified')

adb('shell', 'input', 'keyevent', '4')
time.sleep(0.5)
adb('shell', 'input', 'keyevent', '4')
time.sleep(0.5)

# Verify Mine -> Download Manager & Settings
tap('我的')
time.sleep(0.6)
mine_texts = texts(snapshot())
print('Mine:', mine_texts)
for item in ['下载管理', '最近播放', '设置', '检查更新']:
    assert item in mine_texts, f'Missing {item} in Mine'

tap('下载管理')
time.sleep(0.6)
dl_texts = texts(snapshot())
assert '正在下载' in dl_texts and '下载失败' in dl_texts and '下载完成' in dl_texts
adb('shell', 'input', 'keyevent', '4')
time.sleep(0.5)

tap('设置')
time.sleep(0.6)
set_texts = texts(snapshot())
assert '下载保存位置' in set_texts and '同时下载任务数' in set_texts and '默认播放音质' in set_texts
adb('shell', 'input', 'keyevent', '4')
time.sleep(0.5)

print('PASS: Full Windows-parity UI smoke test succeeded')
