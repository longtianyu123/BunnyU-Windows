"""Keep signing secrets outside Git; prepare a signed Android update manifest."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

ROOT = Path(__file__).resolve().parents[1]
VAULT = Path.home() / '.bunnyu' / 'android-release'

def initialize():
    VAULT.mkdir(parents=True, exist_ok=True)
    key_path = VAULT / 'update-signing.pem'
    if not key_path.exists():
        key = ec.generate_private_key(ec.SECP256R1())
        key_path.write_bytes(key.private_bytes(serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    key = serialization.load_pem_private_key(key_path.read_bytes(), password=None)
    public = base64.b64encode(key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode()
    properties = VAULT / 'signing.properties'
    if not properties.exists():
        store = VAULT / 'bunnyu-release.jks'
        if store.exists():
            raise RuntimeError('Existing keystore without properties; restore its original password file.')
        password = secrets.token_urlsafe(32)
        env = dict(os.environ, BUNNY_SIGN_PASSWORD=password)
        subprocess.run(['keytool', '-genkeypair', '-keystore', str(store), '-storetype', 'JKS', '-storepass:env', 'BUNNY_SIGN_PASSWORD', '-keypass:env', 'BUNNY_SIGN_PASSWORD', '-alias', 'bunnyu', '-keyalg', 'RSA', '-keysize', '3072', '-validity', '10000', '-dname', 'CN=BunnyU Android, O=BunnyU'], env=env, check=True, capture_output=True)
        properties.write_text(f'storeFile={store.as_posix()}\nstorePassword={password}\nkeyAlias=bunnyu\nkeyPassword={password}\n', encoding='utf-8')
    return key, public

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--notes', default='兔U安卓版：原生无障碍浏览与播放，代理多线程自动更新。')
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    key, public = initialize()
    if not args.apk:
        print('Update public key:', public)
        print('Signing files:', VAULT)
        return
    gradle = (ROOT / 'app/build.gradle').read_text(encoding='utf-8')
    code = int(re.search(r'versionCode\s+(\d+)', gradle).group(1))
    version = re.search(r"versionName\s+'([^']+)'", gradle).group(1)
    sdk = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    if not sdk:
        raise RuntimeError('Set ANDROID_HOME to validate the APK before signing its manifest.')
    candidates = sorted((Path(sdk) / 'build-tools').glob('*/aapt.exe' if os.name == 'nt' else '*/aapt'))
    if not candidates:
        raise RuntimeError('Android SDK build-tools/aapt is required.')
    metadata = subprocess.check_output([str(candidates[-1]), 'dump', 'badging', str(args.apk)]).decode('utf-8', errors='replace')
    identity = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", metadata)
    if not identity or identity.groups() != ('net.bunnyu.android', str(code), version) or 'application-debuggable' in metadata:
        raise RuntimeError('APK identity/version does not match the release source, or APK is debuggable.')
    apk = args.apk.read_bytes()
    manifest = dict(versionCode=code, versionName=version, packageName='net.bunnyu.android', apkUrl=f'https://github.com/longtianyu123/BunnyU-Windows/releases/download/android-v{version}/BunnyU-Android-{version}.apk', size=len(apk), sha256=hashlib.sha256(apk).hexdigest(), notes=args.notes)
    payload = '\n'.join(str(manifest[k]) for k in ['versionCode', 'versionName', 'packageName', 'apkUrl', 'size', 'sha256', 'notes']).encode()
    manifest['signature'] = base64.b64encode(key.sign(payload, ec.ECDSA(hashes.SHA256()))).decode()
    source = (ROOT / 'app/src/main/java/net/bunnyu/android/UpdateManifest.java').read_text(encoding='utf-8')
    if public not in source:
        raise RuntimeError('APK source must pin the same update public key before release.')
    output = args.output or args.apk.with_name('android-update.json')
    output.write_text(json.dumps(manifest, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    print('Signed manifest:', output)

if __name__ == '__main__':
    main()
