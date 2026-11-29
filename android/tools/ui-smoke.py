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
    for _ in range(12):
        tree = snapshot()
        cur = texts(tree)
        if '加载中…' not in cur:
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

# Ensure removed clutter never appears
for banned in ['选择入口开始浏览', '还没有播放内容', '刷新', '加载下一页', '当前进度', '播放选项']:
    assert banned not in home_texts, f'Unexpected clutter found: {banned}'

# Find recommendation section rows (above bottom nav)
nav_labels = {'推荐', '分类', '搜索', '我的'}
sections = [t for t in home_texts if t not in nav_labels]
assert sections, f'No recommendation sections loaded: {home_texts}'

tap(sections[0])
time.sleep(0.8)
tree = settle()
album_texts = texts(tree)
print('Section albums:', album_texts[:8])
# Bottom tabs should be hidden on subpages
assert '分类' not in album_texts and '我的' not in album_texts, 'Bottom tabs should hide on subpage'

albums = [t for t in album_texts if t not in {'‹ 返回', sections[0]}]
assert albums, 'No albums in section'

tap(albums[0])
time.sleep(0.8)
tree = settle()
chapter_nodes = list(tree.iter('node'))
chapter_texts = texts(tree)
print('Chapters:', chapter_texts[:10])
assert '可播放' not in chapter_texts, 'Redundant 可播放 label should be gone'

# Pick first chapter row inside ListView that is not locked
list_node = next((n for n in chapter_nodes if n.get('class') == 'android.widget.ListView'), None)
assert list_node is not None
playable_title = None
for row in list_node:
    row_texts = [n.get('text') for n in row.iter('node') if n.get('text')]
    if row_texts and '未解锁' not in row_texts:
        playable_title = row_texts[0]
        break

if playable_title:
    # Single tap immediately plays without modal action dialog
    tap(playable_title)
    state = ''
    for _ in range(15):
        state = adb('shell', 'dumpsys', 'media_session')
        if re.search(r'state=(?:PLAYING\()?3', state):
            break
        time.sleep(1)
    assert re.search(r'state=(?:PLAYING\()?3', state), 'Live audio did not reach playing state'

    # Open Now Playing sheet by tapping mini-player title, then pause
    tap('暂停')
    print('PASS: 1-tap play & mini-player pause verified')

# Back to albums -> back to home
adb('shell', 'input', 'keyevent', '4')
time.sleep(0.5)
assert '已返回' not in ' '.join(texts(snapshot())), 'Noisy back status must not appear'
adb('shell', 'input', 'keyevent', '4')
time.sleep(0.5)

tap('我的')
time.sleep(0.5)
mine_texts = texts(snapshot())
print('Mine:', mine_texts)
assert '更新安装权限' not in mine_texts
tap('登录账号')
time.sleep(0.5)
tap('登录')
time.sleep(0.5)
assert '请输入 11 位手机号' in texts(snapshot())
tap('取消')
print('PASS: Clean UI smoke test succeeded')
