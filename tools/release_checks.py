# Python · release_checks.py · Python 3 / Android build-tools 34 · 发布证据、签名和资产闸门
from __future__ import annotations

import argparse
import base64
import binascii
import hashlib
import json
import os
import re
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

# 正式 1.5.0 的公有证书；维护线覆盖升级必须使用同一证书，不接受环境变量覆盖。
RELEASE_CERT_SHA256 = 'd95f4b5986005e90e98a074ac4c918ccd63af338202bbfd81d8e0607b67d8874'
SIGNING_SECRETS = ('KEYSTORE_BASE64', 'KEYSTORE_STORE_PASSWORD', 'KEYSTORE_KEY_ALIAS', 'KEYSTORE_KEY_PASSWORD')


def verify_junit(directory: Path, minimum_tests: int = 221) -> dict:
    reports = sorted(directory.glob('TEST-*.xml'))
    if not reports:
        raise ValueError('缺少核心 JVM 测试 XML 报告')
    totals = dict.fromkeys(('tests', 'failures', 'errors', 'skipped'), 0)
    for report in reports:
        suite = ET.parse(report).getroot()
        if suite.tag != 'testsuite':
            raise ValueError(f'不支持的 JVM 报告格式：{report.name}')
        counts = {}
        for key in totals:
            value = suite.get(key, '')
            if not re.fullmatch(r'\d+', value):
                raise ValueError(f'JVM 报告计数缺失或无效：{report.name}.{key}')
            counts[key] = int(value)
        cases = suite.findall('testcase')
        actual = {'tests': len(cases), **{
            key: sum(case.find(tag) is not None for case in cases)
            for key, tag in [('failures', 'failure'), ('errors', 'error'), ('skipped', 'skipped')]
        }}
        if counts != actual:
            raise ValueError(f'JVM 报告计数与测试记录不一致：{report.name}')
        for key in totals:
            totals[key] += counts[key]
    if totals['tests'] < minimum_tests or any(totals[key] for key in ('failures', 'errors', 'skipped')):
        raise ValueError(f'核心 JVM 回归未通过完整闸门：{totals}，至少需要 {minimum_tests} 项')
    return {**totals, 'minimum_tests': minimum_tests, 'reports': len(reports), 'passed': True}


def verify_signer_output(output: str, expected_digest: str | None = RELEASE_CERT_SHA256) -> str:
    lines = output.splitlines()
    counts = [line.partition(':')[2].strip() for line in lines if line.startswith('Number of signers:')]
    # 先计数再检查摘要，避免格式错误的第二签名者被正则过滤后误判为单签名者。
    signers = [line for line in lines
               if line.startswith('Signer #') and ' certificate SHA-256 digest:' in line]
    if len(signers) != 1 or (counts and counts != ['1']):
        raise ValueError('APK 必须恰好包含一个签名者')
    signer = re.fullmatch(r'Signer #1 certificate SHA-256 digest:[ \t]*([^\r\n]*?)[ \t]*', signers[0])
    if signer is None:
        raise ValueError('APK 必须恰好包含一个签名者，编号为 1')
    raw_digest = signer.group(1)
    if not re.fullmatch(r'(?:[0-9a-fA-F]{64}|(?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2})', raw_digest):
        raise ValueError('APK 签名证书 SHA-256 摘要格式无效')
    digest = raw_digest.replace(':', '').lower()
    if expected_digest is not None and digest != expected_digest.replace(':', '').lower():
        raise ValueError('正式 APK 的签名证书与固定维护线证书不一致，或签名者数量不为 1')
    return digest


def verify_signature(apk: Path, apksigner: str = 'apksigner',
                     expected_digest: str | None = RELEASE_CERT_SHA256) -> dict:
    result = subprocess.run([apksigner, 'verify', '--verbose', '--print-certs', str(apk)],
                            capture_output=True, text=True, check=False)
    if result.returncode != 0:
        raise ValueError('正式 APK 签名有效性／完整性验证失败')
    digest = verify_signer_output(result.stdout, expected_digest)
    return {'apk': str(apk), 'certificate_sha256': digest,
            'sha256': sha256(apk), 'bytes': apk.stat().st_size, 'passed': True}


def property_value(value: str) -> str:
    # Properties.load(InputStream) 使用 ISO-8859-1；转义分隔符、空白和 Unicode，保留原口令。
    result = []
    for character in value:
        code = ord(character)
        if character in '\\ =:#!':
            result.append('\\' + character)
        elif character in '\n\r\t\f':
            result.append({'\n': '\\n', '\r': '\\r', '\t': '\\t', '\f': '\\f'}[character])
        elif code < 32 or code > 126:
            encoded = character.encode('utf-16-be')
            result.extend('\\u' + encoded[index:index + 2].hex() for index in range(0, len(encoded), 2))
        else:
            result.append(character)
    return ''.join(result)


def restore_signing(root: Path, environment: dict) -> None:
    missing = [name for name in SIGNING_SECRETS if not environment.get(name)]
    if missing:
        raise ValueError('缺少正式签名 Secrets：' + ' / '.join(missing))
    try:
        keystore = base64.b64decode(''.join(environment['KEYSTORE_BASE64'].split()), validate=True)
    except (ValueError, binascii.Error):
        raise ValueError('KEYSTORE_BASE64 不是有效的 Base64 密钥库') from None
    if not keystore:
        raise ValueError('KEYSTORE_BASE64 解码后为空')
    store_path = root / '.ci-release.jks'
    properties_path = root / 'keystore.properties'
    if store_path.exists() or properties_path.exists():
        raise FileExistsError('拒绝覆盖已有的本地签名配置')
    properties = '\n'.join([
        'storeFile=.ci-release.jks',
        'storePassword=' + property_value(environment['KEYSTORE_STORE_PASSWORD']),
        'keyAlias=' + property_value(environment['KEYSTORE_KEY_ALIAS']),
        'keyPassword=' + property_value(environment['KEYSTORE_KEY_PASSWORD']),
        '',
    ])
    with os.fdopen(os.open(store_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as stream:
        stream.write(keystore)
    with os.fdopen(os.open(properties_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w', encoding='ascii') as stream:
        stream.write(properties)


def sha256(path: Path) -> str:
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def checksums(files: list[Path]) -> str:
    if len(files) != 3 or len({path.name for path in files}) != 3:
        raise ValueError('发布资产必须恰好包含 APK、mapping 和源码归档三项')
    if sorted(path.suffix for path in files) != ['.apk', '.txt', '.zip']:
        raise ValueError('发布资产类型不完整')
    lines = []
    for path in sorted(files, key=lambda path: path.name):
        if not path.is_file() or path.stat().st_size == 0 or re.search(r'[\r\n\\]', path.name):
            raise ValueError('发布资产不存在、为空或文件名无效')
        lines.append(f'{sha256(path)}  {path.name}\n')
    return ''.join(lines)


def write_json(path: Path, result: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('x', encoding='utf-8') as stream:
        stream.write(json.dumps(result, ensure_ascii=False, indent=2) + '\n')


def main() -> None:
    parser = argparse.ArgumentParser(description='正式发布的测试、签名、密钥还原和校验和闸门。')
    commands = parser.add_subparsers(dest='command', required=True)
    junit = commands.add_parser('junit')
    junit.add_argument('--directory', type=Path, required=True)
    junit.add_argument('--out', type=Path, required=True)
    signature = commands.add_parser('signature')
    signature.add_argument('--apk', type=Path, required=True)
    signature.add_argument('--apksigner', default='apksigner')
    signature.add_argument('--skip-cert-pinning', action='store_true',
                           help='只校验签名有效且唯一签名者，不要求固定维护线证书（fork 自用构建）')
    signature.add_argument('--out', type=Path, required=True)
    restore = commands.add_parser('restore-signing')
    restore.add_argument('--root', type=Path, default=Path('.'))
    sums = commands.add_parser('checksums')
    sums.add_argument('--files', type=Path, nargs='+', required=True)
    sums.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    if args.command == 'restore-signing':
        restore_signing(args.root, os.environ)
    elif args.command == 'checksums':
        content = checksums(args.files)
        with args.out.open('x', encoding='utf-8', newline='\n') as stream:
            stream.write(content)
    else:
        result = (verify_junit(args.directory) if args.command == 'junit'
                  else verify_signature(args.apk, args.apksigner,
                                        None if args.skip_cert_pinning else RELEASE_CERT_SHA256))
        write_json(args.out, result)
        print(json.dumps(result, ensure_ascii=False))


if __name__ == '__main__':
    main()
